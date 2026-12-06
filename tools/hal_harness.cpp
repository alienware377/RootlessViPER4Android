// Does the rooted HAL do what the app asks of it?
//
// Compile every engine source as for tools/param_harness.cpp (x86_64 objects),
// plus app/src/main/cpp/EELStdOutExtension.c, then:
//   $NDK/x86_64-linux-android29-clang++ -O1 -w -std=c++17 -static-libstdc++ \
//       -I $J -I app/src/main/cpp/libjamesdsp/VeryOldOpen_source_edition/Audio_Engine/eclipse_libjamesdsp_free_bp/jni \
//       -Wl,--wrap=malloc -Wl,--wrap=calloc -Wl,--wrap=realloc -Wl,--wrap=free \
//       tools/hal_harness.cpp <engine objects> -lm -llog -o tools/hal_x86
//
// It includes the HAL's own translation unit and drives rv4a_command the way
// AudioFlinger does, with the exact payload sequences JamesDspRemoteEngine
// sends (char buffers, impulse response partitions, hashes, enables), then
// checks the engine state. Each section is one way root mode used to differ
// from rootless: cards that could not be switched off, a Liveprog script that
// could never be enabled, settings lost on SET_CONFIG, a leaked engine, the
// linear phase switch, the processing order reset, true-stereo impulse
// responses, and the rate impulse responses are resampled to.
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>
#include <math.h>
#include <vector>
#include <string>
#include <algorithm>

// ---- live allocation tracking (only what our objects allocate) ----
extern "C" {
void *__real_malloc(size_t);
void *__real_calloc(size_t, size_t);
void *__real_realloc(void *, size_t);
void __real_free(void *);
}
#define TBL (1u << 21)
static void *g_ptr[TBL];
static size_t g_sz[TBL];
static long long g_live = 0;
static int g_track = 0;
static size_t slot(void *p) { return ((uintptr_t)p >> 4) & (TBL - 1); }
static void addp(void *p, size_t n)
{
	if (!p || !g_track) return;
	size_t i = slot(p);
	while (g_ptr[i] && g_ptr[i] != (void *)1) i = (i + 1) & (TBL - 1);
	g_ptr[i] = p; g_sz[i] = n; g_live += (long long)n;
}
static void delp(void *p)
{
	if (!p) return;
	size_t i = slot(p);
	for (size_t k = 0; k < TBL; k++, i = (i + 1) & (TBL - 1))
	{
		if (!g_ptr[i]) return;
		if (g_ptr[i] == p) { g_live -= (long long)g_sz[i]; g_ptr[i] = (void *)1; return; }
	}
}
extern "C" void *__wrap_malloc(size_t n) { void *p = __real_malloc(n); addp(p, n); return p; }
extern "C" void *__wrap_calloc(size_t a, size_t b) { void *p = __real_calloc(a, b); addp(p, a * b); return p; }
extern "C" void *__wrap_realloc(void *o, size_t n) { delp(o); void *p = __real_realloc(o, n); addp(p, n); return p; }
extern "C" void __wrap_free(void *p) { delp(p); __real_free(p); }

#include "../app/src/main/cpp/hal/JamesDspHalEffect.cpp"
#include "hal_vdc_blob.h"

// Rubber Band is loaded at run time by Effects/rubberband.c, so the engine
// objects link as they are.

static int failures = 0;
static void check(const char *what, bool ok, const char *detail = "")
{
	printf("  %-60s %-4s %s\n", what, ok ? "ok" : "FAIL", detail);
	if (!ok) failures++;
}

static effect_handle_t h;
static rv4a_context *C() { return (rv4a_context *)h; }

static int cmd(uint32_t code, void *data, uint32_t size)
{
	int reply = 0; uint32_t rs = sizeof(int);
	return (*h)->command(h, code, size, data, &rs, &reply);
}
static int setParamRaw(int32_t id, const void *val, uint32_t vsize)
{
	std::vector<uint8_t> b(sizeof(effect_param_t) + 4 + ((vsize + 3) & ~3u));
	effect_param_t *p = (effect_param_t *)b.data();
	p->status = 0; p->psize = 4; p->vsize = vsize;
	memcpy(p->data, &id, 4);
	memcpy(p->data + 4, val, vsize);
	return cmd(EFFECT_CMD_SET_PARAM, b.data(), (uint32_t)b.size());
}
static void setShort(int32_t id, int16_t v) { setParamRaw(id, &v, 2); }
static void setInt(int32_t id, int32_t v) { setParamRaw(id, &v, 4); }
static void setFloats(int32_t id, const std::vector<float> &v) { setParamRaw(id, v.data(), (uint32_t)(v.size() * 4)); }
static int32_t getInt(int32_t id)
{
	uint8_t q[sizeof(effect_param_t) + 8] = {0};
	effect_param_t *p = (effect_param_t *)q; p->psize = 4; p->vsize = 4; memcpy(p->data, &id, 4);
	rv4a_reply_1x4_1x4 r; uint32_t rs = sizeof(r);
	if ((*h)->command(h, EFFECT_CMD_GET_PARAM, sizeof(q), q, &rs, &r) != 0) return -1;
	return r.data;
}
// setParameterCharBuffer from AudioEffectExtensions.kt
static void charBuffer(int32_t send, int32_t commit, const char *s)
{
	size_t len = strlen(s);
	int parts = (int)((len + 255) / 256);
	int32_t info[2] = { parts, 256 };
	setParamRaw(8888, info, 8);
	for (int i = 0; i < parts; i++)
	{
		char chunk[256] = {0};
		size_t n = len - (size_t)i * 256; if (n > 256) n = 256;
		memcpy(chunk, s + (size_t)i * 256, n);
		setParamRaw(send, chunk, 256);
	}
	setShort(commit, 1);
}
static void config(uint32_t rate)
{
	effect_config_t cfg; memset(&cfg, 0, sizeof(cfg));
	cfg.inputCfg.samplingRate = cfg.outputCfg.samplingRate = rate;
	cfg.inputCfg.format = cfg.outputCfg.format = AUDIO_FORMAT_PCM_FLOAT;
	cfg.inputCfg.channels = cfg.outputCfg.channels = AUDIO_CHANNEL_OUT_STEREO;
	cfg.outputCfg.accessMode = EFFECT_BUFFER_ACCESS_WRITE;
	cmd(EFFECT_CMD_SET_CONFIG, &cfg, sizeof(cfg));
}
static effect_uuid_t U() { return rv4a_descriptor.uuid; }
static void create() { effect_uuid_t u = U(); EffectCreate(&u, 0, 0, &h); }

int main()
{
	printf("== HAL glue harness ==\n");
	char d[160];

	// ---- 1: switching effects OFF in root mode --------------------------
	printf("\n[1] enable ids switched off (what the app sends when the card is turned off)\n");
	create(); config(48000); cmd(EFFECT_CMD_ENABLE, 0, 0);
	{
		// compander: 115 payload then 1200 (setCompanderInternal)
		std::vector<float> v = { 0.22f, 2, 0, 95, 200, 400, 800, 1600, 3400, 7500, .4f, .4f, .4f, .4f, .4f, .4f, .4f };
		setFloats(115, v); setShort(1200, 1);
		int on = C()->dsp.compEnabled;
		setFloats(115, v); setShort(1200, 0);
		snprintf(d, sizeof d, "on=%d after-off=%d", on, C()->dsp.compEnabled);
		check("1200 off clears compEnabled", on == 1 && C()->dsp.compEnabled == 0, d);
	}
	{
		std::vector<float> v = { 0, -1 };
		const float f[15] = { 25,40,63,100,160,250,400,630,1000,1600,2500,4000,6300,10000,16000 };
		for (int i = 0; i < 15; i++) v.push_back(f[i]);
		for (int i = 0; i < 15; i++) v.push_back(3.0f);
		setFloats(116, v); setShort(1202, 1);
		int on = C()->dsp.equalizerEnabled;
		setShort(1202, 0);   // setMultiEqualizerInternal(false): no 116, just 1202=0
		snprintf(d, sizeof d, "on=%d after-off=%d", on, C()->dsp.equalizerEnabled);
		check("1202 off clears equalizerEnabled", on == 1 && C()->dsp.equalizerEnabled == 0, d);
	}
	{
		setShort(188, 2); setShort(1208, 1);
		int on = C()->dsp.crossfeedEnabled;
		setShort(1208, 0);   // setCrossfeed(false): only 1208=0
		snprintf(d, sizeof d, "on=%d after-off=%d", on, C()->dsp.crossfeedEnabled);
		check("1208 off clears crossfeedEnabled", on == 1 && C()->dsp.crossfeedEnabled == 0, d);
	}
	{
		charBuffer(12001, 10009, kVdc); setInt(25001, 1234); setShort(1212, 1);
		int on = C()->dsp.ddcEnabled;
		setShort(1212, 0);   // setVdcInternal(false): only 1212=0
		snprintf(d, sizeof d, "on=%d after-off=%d", on, C()->dsp.ddcEnabled);
		check("1212 off clears ddcEnabled", on == 1 && C()->dsp.ddcEnabled == 0, d);
	}
	{   // controls that do work
		setShort(112, 6); setShort(1201, 1); int on = C()->dsp.bassBoostEnabled; setShort(1201, 0);
		snprintf(d, sizeof d, "on=%d after-off=%d", on, C()->dsp.bassBoostEnabled);
		check("(control) 1201 off clears bassBoostEnabled", on == 1 && C()->dsp.bassBoostEnabled == 0, d);
	}

	// ---- 2: liveprog with a valid script --------------------------------
	printf("\n[2] liveprog: valid script committed, then 1213=1\n");
	{
		const char *script = "desc: half gain\n@init\ng=0.5;\n@sample\nspl0=spl0*g;\nspl1=spl1*g;\n";
		charBuffer(12001, 10010, script); setInt(25002, 4321); setShort(1213, 1);
		snprintf(d, sizeof d, "compiled=%d haveLiveprog=%d liveprogEnabled=%d",
				 C()->dsp.eel.compileSucessfully, (int)C()->haveLiveprog, C()->dsp.liveprogEnabled);
		check("valid script can be switched on", C()->dsp.liveprogEnabled == 1, d);
		// a script the parser refuses must not have its hash kept, or the app
		// sees a match and never sends a corrected one
		charBuffer(12001, 10010, "@init\ng=0.5;\n"); setInt(25002, 999);
		snprintf(d, sizeof d, "haveLiveprog=%d hash read back=%d", (int)C()->haveLiveprog, getInt(30002));
		check("rejected script is not marked loaded or hashed", !C()->haveLiveprog && getInt(30002) != 999, d);
		// the same for a DDC file the parser refuses (fewer than five numbers),
		// sent after the valid one from [1]
		charBuffer(12001, 10009, "SR_44100:1,2,3\nSR_48000:1,2,3\n"); setInt(25001, 777);
		snprintf(d, sizeof d, "haveDdc=%d hash read back=%d", (int)C()->haveDdc, getInt(30001));
		check("rejected DDC file is not marked loaded or hashed", !C()->haveDdc && getInt(30001) != 777, d);
	}
	EffectRelease(h);

	// ---- 3: a second SET_CONFIG (output thread reconfigured / chain moved) ----
	printf("\n[3] second SET_CONFIG after settings were applied\n");
	create(); config(48000); cmd(EFFECT_CMD_ENABLE, 0, 0);
	setShort(112, 9); setShort(1201, 1);
	setFloats(26018, { 25, 30, 35, -20, 3, 100 }); setShort(26118, 1);
	int bb = C()->dsp.bassBoostEnabled, tp = C()->dsp.tapeEnabled;
	config(44100);
	snprintf(d, sizeof d, "before: bass=%d tape=%d  after: bass=%d tape=%d  active=%d",
			 bb, tp, C()->dsp.bassBoostEnabled, C()->dsp.tapeEnabled, (int)C()->active);
	check("settings survive a re-config", C()->dsp.bassBoostEnabled == 1 && C()->dsp.tapeEnabled == 1, d);
	snprintf(d, sizeof d, "graphicEq hash slot after re-config = %d", getInt(30000));
	printf("  %s\n", d);
	EffectRelease(h);

	// ---- 4: first SET_CONFIG leaks EffectCreate's engine ----------------
	printf("\n[4] memory: create+release vs create+SET_CONFIG+release\n");
	{
		create(); EffectRelease(h);            // warm up process-wide tables
		g_track = 1; long long base = g_live;
		create(); EffectRelease(h);
		long long a = g_live - base;
		base = g_live;
		create(); config(48000); EffectRelease(h);
		long long b = g_live - base;
		base = g_live; create(); long long one = g_live - base; EffectRelease(h);
		printf("  one EffectCreate engine holds %lld B\n", one);
		g_track = 0;
		snprintf(d, sizeof d, "left live: create/release=%lld B, with SET_CONFIG=%lld B", a, b);
		check("first SET_CONFIG frees EffectCreate's engine", b <= a, d);
	}

	// ---- 5: linear-phase toggle in root mode ----------------------------
	printf("\n[5] GraphicEQ linear phase toggled (curve unchanged)\n");
	{
		create(); config(48000); cmd(EFFECT_CMD_ENABLE, 0, 0);
		const char *geq = "GraphicEQ: 20 0; 100 6; 1000 -6; 4000 6; 16000 0";
		// first sync: hash differs, payload + hash + enable
		setShort(26011, 0);
		if (getInt(30000) != 777) { charBuffer(12001, 10006, geq); setInt(25000, 777); }
		setShort(1210, 1);
		unsigned len0 = C()->dsp.arbMag.keptLen;
		std::vector<float> before(C()->dsp.arbMag.filterL, C()->dsp.arbMag.filterL + len0);
		// user flips linear phase: app sends 26011=1, then setGraphicEqInternal
		// reads hash 30000, finds it equal and skips the payload
		setShort(26011, 1);
		bool resent = false;
		if (getInt(30000) != 777) { charBuffer(12001, 10006, geq); setInt(25000, 777); resent = true; }
		setShort(1210, 1);
		unsigned len1 = C()->dsp.arbMag.keptLen;
		bool same = len1 == len0 && memcmp(before.data(), C()->dsp.arbMag.filterL, len0 * 4) == 0;
		snprintf(d, sizeof d, "linearPhase=%d resent=%d keptLen %u->%u filter unchanged=%d genLen=%u",
				 C()->dsp.arbMag.linearPhase, (int)resent, len0, len1, (int)same, C()->dsp.arbMag.instance.filterLen);
		check("loaded filter follows the phase toggle", !same, d);
		// what rootless does: re-send the string after the toggle
		ArbitraryResponseEqualizerStringParser(&C()->dsp, (char *)geq);
		bool same2 = C()->dsp.arbMag.keptLen == len0 && memcmp(before.data(), C()->dsp.arbMag.filterL, len0 * 4) == 0;
		snprintf(d, sizeof d, "after re-send: keptLen=%u unchanged=%d", C()->dsp.arbMag.keptLen, (int)same2);
		printf("  (reference) %s\n", d);
		EffectRelease(h);
	}

	// ---- 6: chain order cannot be reset ---------------------------------
	printf("\n[6] chain order: custom, then an empty 26012 (the only reset the wire could carry)\n");
	{
		create(); config(48000);
		int def0 = C()->dsp.chainOrder[0];
		int32_t order[3] = { JDSP_EFX_MAXIMIZER, JDSP_EFX_BALANCE, JDSP_EFX_TAPE };
		setParamRaw(26012, order, sizeof order);
		int cust0 = C()->dsp.chainOrder[0];
		setParamRaw(26012, order, 0);
		snprintf(d, sizeof d, "default[0]=%d custom[0]=%d after empty=%d", def0, cust0, C()->dsp.chainOrder[0]);
		check("an empty order restores the default", C()->dsp.chainOrder[0] == def0, d);
		// what JamesDspRemoteEngine.setChainOrder(null) sends now
		setParamRaw(26012, order, sizeof order);
		int32_t reset = -1;
		setParamRaw(26012, &reset, sizeof reset);
		bool same = C()->dsp.chainCount > 0;
		JamesDSPLib ref;
		memset(&ref, 0, sizeof(ref));
		JamesDSPResetChainOrder(&ref);
		same = same && C()->dsp.chainCount == ref.chainCount &&
			memcmp(C()->dsp.chainOrder, ref.chainOrder, ref.chainCount * sizeof(int)) == 0;
		snprintf(d, sizeof d, "after -1: count %d, matches the default chain %d", C()->dsp.chainCount, (int)same);
		check("the app's reset marker restores the default", same, d);
		EffectRelease(h);
	}

	// ---- 7: a true-stereo (4 channel) impulse response -------------------
	printf("\n[7] convolver: 4-channel IR as JdspImpResToolbox emits for true-stereo files\n");
	{
		create(); config(48000); cmd(EFFECT_CMD_ENABLE, 0, 0);
		const int frames = 2048, ch = 4;
		std::vector<float> ir(frames * ch, 0.0f);
		for (int c = 0; c < ch; c++) ir[c] = (c == 0 || c == 3) ? 1.0f : 0.0f;
		// setParameterImpulseResponseBuffer
		int total = (int)ir.size(), parts = (total + 4095) / 4096;
		int32_t info[4] = { total, ch, 0, parts };
		setParamRaw(9999, info, 16);
		std::vector<float> fin(parts * 4096, 0.0f); memcpy(fin.data(), ir.data(), total * 4);
		for (int i = 0; i < parts; i++) setParamRaw(12000, fin.data() + i * 4096, 4096 * 4);
		setShort(10004, 1); setInt(25003, 99); setShort(1205, 1);
		snprintf(d, sizeof d, "haveIr=%d convolverEnabled=%d", (int)C()->haveIr, C()->dsp.convolverEnabled);
		check("4-channel IR loads and enables", C()->dsp.convolverEnabled == 1, d);
		// reference: the engine itself takes it
		int rc = Convolver1DLoadImpulseResponse(&C()->dsp, ir.data(), ch, frames, 1);
		printf("  (reference) Convolver1DLoadImpulseResponse(4 ch) direct = %d\n", rc);
		EffectRelease(h);
	}

	// ---- 8: the rate the app resamples IRs to vs the rate the engine runs ----
	printf("\n[8] 20001 (read by setConvolver as targetSampleRate) vs engine fs\n");
	{
		const uint32_t rates[] = { 44100, 48000, 88200, 96000, 192000 };
		for (uint32_t r : rates)
		{
			create(); config(r);
			snprintf(d, sizeof d, "stream %u: 20001=%d engine fs=%.0f asrc=%d", r, getInt(20001), C()->dsp.fs, C()->dsp.enableASRC);
			check("IR target rate equals engine rate", getInt(20001) == (int)C()->dsp.fs, d);
			EffectRelease(h);
		}
	}

	// ---- 9: bass boost gain finer than a whole dB ------------------------
	printf("\n[9] bass boost at 7.4 dB, as JamesDspRemoteEngine.setBassBoost sends it\n");
	{
		create(); config(48000);
		setShort(112, 7); setShort(26200, 740); setShort(1201, 1);
		snprintf(d, sizeof d, "maxGain %.2f dB", C()->dsp.dbb.maxGain);
		check("gain arrives to the hundredth of a dB", fabsf(C()->dsp.dbb.maxGain - 7.4f) < 1e-3f, d);
		EffectRelease(h);
	}

	// ---- 10: cards the remote engine used to drop ------------------------
	printf("\n[10] limiter mode and spectrum extension, as the remote engine sends them\n");
	{
		create(); config(48000);
		setFloats(1500, { -0.5f, 60.0f, 0.0f, 3.0f });
		snprintf(d, sizeof d, "limiter.mode %d", C()->dsp.limiter.mode);
		check("1500 carries the limiter mode", C()->dsp.limiter.mode == 3, d);
		setFloats(26022, { 7600.0f, 30.0f }); setShort(26122, 1);
		snprintf(d, sizeof d, "spectrumExtEnabled %d", C()->dsp.spectrumExtEnabled);
		check("26022 / 26122 switch spectrum extension on", C()->dsp.spectrumExtEnabled == 1, d);
		setShort(26122, 0);
		check("26122 switches it off again", C()->dsp.spectrumExtEnabled == 0, "");
		EffectRelease(h);
	}

	// ---- 11: the binaural upmix's head set ----------------------------------
	// The sequence JamesDspRemoteEngine.setBinauralInternal sends: geometry on
	// 9997, 4096-float parts on 12002, commit 10011, hash 25004, then the
	// values on 26024 and the switch on 26124. None of these ids may fall
	// through to the default arm, which would accept them and do nothing.
	printf("\n[11] binaural: head set payload, hash and switch\n");
	{
		const int taps = 256, total = BIN_SPEAKERS * 2 * taps, parts = (total + 4095) / 4096;
		std::vector<float> set(parts * 4096, 0.0f);
		for (int i = 0; i < BIN_SPEAKERS * 2; i++) set[i * taps + 20] = 0.5f;
		auto sendSet = [&](const std::vector<float> &v, int sendParts, int32_t hash) {
			int32_t info[6] = { total, BIN_SPEAKERS, taps, 48000, 20, parts };
			setParamRaw(9997, info, sizeof info);
			for (int i = 0; i < sendParts; i++) setParamRaw(12002, v.data() + i * 4096, 4096 * 4);
			setShort(10011, 1);
			setInt(25004, hash);
		};

		create(); config(48000);
		setFloats(26024, { 80.0f, 40.0f, 60.0f, 40.0f, 25.0f });
		setShort(26124, 1);
		snprintf(d, sizeof d, "binauralEnabled %d", C()->dsp.binauralEnabled);
		check("switch refused before any head set has arrived", C()->dsp.binauralEnabled == 0, d);

		sendSet(set, parts - 1, 11);
		snprintf(d, sizeof d, "haveHrir %d hash %d", (int)C()->haveHrir, getInt(30004));
		check("a set missing a part is discarded and its hash not kept",
			  !C()->haveHrir && getInt(30004) != 11 && C()->dsp.binaural.hrir == nullptr, d);

		std::vector<float> bad = set;
		bad[100] = NAN;
		sendSet(bad, parts, 12);
		snprintf(d, sizeof d, "haveHrir %d hash %d", (int)C()->haveHrir, getInt(30004));
		check("a set with NaN in it is refused and its hash not kept",
			  !C()->haveHrir && getInt(30004) != 12 && C()->dsp.binaural.hrir == nullptr, d);

		int32_t badInfo[6] = { total, 7, taps, 48000, 20, parts };
		setParamRaw(9997, badInfo, sizeof badInfo);
		check("geometry with the wrong speaker count is refused", C()->hrirBuf == nullptr, "");

		sendSet(set, parts, 13);
		snprintf(d, sizeof d, "haveHrir %d hash %d taps %d", (int)C()->haveHrir, getInt(30004),
				 C()->dsp.binaural.hrirTaps);
		check("a whole set loads and its hash reads back on 30004",
			  C()->haveHrir && getInt(30004) == 13 && C()->dsp.binaural.hrirTaps == taps &&
			  C()->dsp.binaural.hrirCOff == 20, d);
		check("26024 reached the engine", C()->dsp.binaural.amountPct == 80.0f, "");
		setShort(26124, 1);
		snprintf(d, sizeof d, "binauralEnabled %d latency %d", C()->dsp.binauralEnabled,
				 BinauralUpmixLatency(&C()->dsp));
		check("26124 switches it on once a set is there",
			  C()->dsp.binauralEnabled == 1 && BinauralUpmixLatency(&C()->dsp) == 1023 + 20, d);

		// A refused set after a good one: the good one keeps playing, but the
		// refused set's hash must not be kept or the app never resends.
		sendSet(bad, parts, 14);
		snprintf(d, sizeof d, "haveHrir %d hash %d", (int)C()->haveHrir, getInt(30004));
		check("a refused set after a good one leaves it playing, hash not kept",
			  C()->haveHrir && C()->dsp.binauralEnabled == 1 && getInt(30004) != 14, d);

		// Geometry refused after a good set, then the rest of the sequence as
		// the app sends it regardless: the parts and the commit find nothing
		// to fill, and the hash must not inherit the good set's success.
		sendSet(set, parts, 16);
		{
			int32_t wrongInfo[6] = { total, 7, taps, 48000, 20, parts };
			setParamRaw(9997, wrongInfo, sizeof wrongInfo);
			for (int i = 0; i < parts; i++) setParamRaw(12002, set.data() + i * 4096, 4096 * 4);
			setShort(10011, 1);
			setInt(25004, 17);
		}
		snprintf(d, sizeof d, "haveHrir %d hash %d taps %d", (int)C()->haveHrir, getInt(30004),
				 C()->dsp.binaural.hrirTaps);
		check("refused geometry after a good set: old set plays, hash not kept",
			  C()->haveHrir && C()->dsp.binauralEnabled == 1 && getInt(30004) != 17, d);

		// The convolver's slot is a different one: no IR here, so not kept.
		setInt(25003, 77);
		check("convolver hash slot still separate", getInt(30003) != 77 && getInt(30004) != 77, "");
		setShort(26124, 0);
		EffectRelease(h);
	}

	// ---- 12: text payloads in slices of any length (12003, engine v9) ------
	printf("\n[12] text payloads: one call per 16 KB (12003) against 256-byte slices (12001)\n");
	{
		check("the descriptor says engine v9", strstr(rv4a_descriptor.name, "engine v9") != nullptr,
			  rv4a_descriptor.name);

		// 12003 as the app sends it: the same geometry as 12001, then slices
		// of up to `slice` bytes with nothing padded.
		auto bigBuffer = [&](int32_t commit, const std::string &s, size_t slice)
		{
			int32_t info[2] = { (int32_t)((s.size() + 255) / 256), 256 };
			setParamRaw(8888, info, 8);
			for (size_t off = 0; off < s.size(); off += slice)
				setParamRaw(12003, s.data() + off, (uint32_t)(slice < s.size() - off ? slice : s.size() - off));
			setShort(commit, 1);
		};
		auto text = [](size_t n)
		{
			std::string s;
			for (size_t i = 0; i < n; i++) s.push_back((char)('a' + (i * 7 + i / 13) % 26));
			return s;
		};

		// The buffer holds the text byte for byte, whatever the slice size, and
		// the rest of it stays zero.
		const size_t sizes[] = { 1, 255, 256, 257, 4000, 16384, 16385, 40000 };
		const size_t slices[] = { 16384, 1000, 7 };
		bool exact = true; char first[96] = "";
		create();
		for (size_t n : sizes)
			for (size_t sl : slices)
			{
				std::string s = text(n);
				int32_t info[2] = { (int32_t)((n + 255) / 256), 256 };
				setParamRaw(8888, info, 8);
				for (size_t off = 0; off < n; off += sl)
					setParamRaw(12003, s.data() + off, (uint32_t)(sl < n - off ? sl : n - off));
				bool ok = C()->stringBuf && C()->stringFilled == n &&
						  memcmp(C()->stringBuf, s.data(), n) == 0;
				for (size_t i = n; ok && i < C()->stringCapacity + 1; i++) ok = C()->stringBuf[i] == 0;
				if (!ok && exact) snprintf(first, sizeof first, "first mismatch: %zu bytes in slices of %zu", n, sl);
				exact &= ok;
			}
		check("slices of any size fill the buffer byte for byte", exact, first);

		// The old and the new path leave the same engine state.
		{
			std::string geq = "GraphicEQ: 20 0; 100 6; 1000 -6; 4000 6; 16000 0";
			config(48000);
			charBuffer(12001, 10006, geq.c_str());
			unsigned lenA = C()->dsp.arbMag.keptLen;
			std::vector<float> a(C()->dsp.arbMag.filterL, C()->dsp.arbMag.filterL + lenA);
			bool hadA = C()->haveGraphicEq;
			// Wipe it so the second load has to produce the filter itself.
			charBuffer(12001, 10006, "GraphicEQ: 20 -9; 1000 9; 16000 -9");
			bigBuffer(10006, geq, 16384);
			unsigned lenB = C()->dsp.arbMag.keptLen;
			bool same = lenA > 0 && lenA == lenB && hadA && C()->haveGraphicEq &&
						memcmp(a.data(), C()->dsp.arbMag.filterL, lenA * 4) == 0;
			snprintf(d, sizeof d, "keptLen %u vs %u", lenA, lenB);
			check("GraphicEQ: same filter through 12001 and 12003", same, d);
			bigBuffer(10006, geq, 9);
			same = lenA == C()->dsp.arbMag.keptLen &&
				   memcmp(a.data(), C()->dsp.arbMag.filterL, lenA * 4) == 0;
			check("GraphicEQ: same filter in 9-byte slices", same, "");
		}
		{
			// A script of 40 KB: a long comment, then something that compiles.
			std::string script = "desc: long\n//" + text(40000) + "\n@init\ng=0.5;\n@sample\nspl0=spl0*g;\nspl1=spl1*g;\n";
			charBuffer(12001, 10010, script.c_str());
			bool oldOk = C()->haveLiveprog;
			bigBuffer(10010, "@init\ng=0.5;\n", 16384);        // refused: no @sample, clears the flag
			bool refused = !C()->haveLiveprog;
			bigBuffer(10010, script, 16384);
			bool newOk = C()->haveLiveprog;
			setInt(25002, 4321); setShort(1213, 1);
			snprintf(d, sizeof d, "old path ok=%d, refused=%d, new path ok=%d, enabled=%d",
					 (int)oldOk, (int)refused, (int)newOk, C()->dsp.liveprogEnabled);
			check("Liveprog 40 KB: loads through both, and can be switched on",
				  oldOk && refused && newOk && C()->dsp.liveprogEnabled == 1, d);
		}
		{
			charBuffer(12001, 10009, kVdc);
			bool oldOk = C()->haveDdc;
			bigBuffer(10009, "SR_44100:1,2,3\nSR_48000:1,2,3\n", 16384);
			bool refused = !C()->haveDdc;
			bigBuffer(10009, kVdc, 16384);
			snprintf(d, sizeof d, "old ok=%d, refused=%d, new ok=%d", (int)oldOk, (int)refused, (int)C()->haveDdc);
			check("DDC: loads through both", oldOk && refused && C()->haveDdc, d);
		}

		// Nothing a caller sends can write outside the buffer.
		{
			int32_t info[2] = { 2, 256 };               // room for 512 bytes
			setParamRaw(8888, info, 8);
			std::string s = text(400);
			setParamRaw(12003, s.data(), 400);
			setParamRaw(12003, s.data(), 200);          // 600 > 512: refused whole
			bool kept = C()->stringFilled == 400;
			setParamRaw(12003, s.data(), 112);          // exactly full
			bool full = C()->stringFilled == 512;
			setParamRaw(12003, s.data(), 1);            // one too many
			setParamRaw(12001, s.data(), 256);          // and 12001 agrees
			snprintf(d, sizeof d, "filled %zu of %zu", C()->stringFilled, C()->stringCapacity);
			check("a slice past the end is refused, the rest is kept", kept && full && C()->stringFilled == 512, d);
			setParamRaw(12003, s.data(), 0);
			check("an empty slice is ignored", C()->stringFilled == 512, "");
		}
		{
			// 12001 and 12003 in one payload carry on from each other.
			int32_t info[2] = { 3, 256 };
			setParamRaw(8888, info, 8);
			std::string s = text(700);
			char chunk[256] = {0}; memcpy(chunk, s.data(), 256);
			setParamRaw(12001, chunk, 256);
			setParamRaw(12003, s.data() + 256, 444);
			check("12001 then 12003 continue at the same offset",
				  C()->stringFilled == 700 && memcmp(C()->stringBuf, s.data(), 700) == 0, "");
		}
		{
			// No geometry, or one that was refused: nothing to fill, and nothing breaks.
			EffectRelease(h); create();
			std::string s = text(300);
			setParamRaw(12003, s.data(), 300);
			setShort(10010, 1);
			int32_t bad[2] = { 0, 256 };
			setParamRaw(8888, bad, 8);
			setParamRaw(12003, s.data(), 300);
			check("12003 without a buffer is ignored", C()->stringBuf == nullptr && !C()->haveLiveprog, "");
		}
		EffectRelease(h);
	}

	printf("\n%d failure(s)\n", failures);
	return failures ? 1 : 0;
}
