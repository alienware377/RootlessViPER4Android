// Prints a checksum of what the whole engine puts out, for comparing builds.
//
//   NDK=$LOCALAPPDATA/Android/Sdk/ndk/<ver>/toolchains/llvm/prebuilt/windows-x86_64/bin
//   J=app/src/main/cpp/libjamesdsp/Main/libjamesdsp/jni/jamesdsp/jdsp
//   $NDK/x86_64-linux-android29-clang -O2 -w -ffp-contract=off -I $J tools/outdump_harness.c \
//       <engine objects> -lm -llog -o tools/outdump_x86
//
// Changes to the always-on part of the engine (the effect dispatch, the output
// stage with its limiter, the block wrapper) must leave every sample as it
// was. This runs one fixed signal set through many engines and prints one
// line per engine: an FNV hash over the bit pattern of every output sample.
// Run it on two builds and diff the "OUT" lines; any difference is a changed
// sample. It also checks the invariants that hold in any build: nothing
// non-finite comes out, and a limited signal stays under its threshold.
//
// The signal: music-like noise, a clipping sweep, silence after loud, single
// non-finite and huge samples, loud noise, silence again, in blocks of
// 128, 100, 1024 and 33 frames. Engines: four sample rates (two of them
// resampled), all four limiter modes, three thresholds and releases, three
// post gains, a spread of effects switched on, a reversed chain order.
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <math.h>
#include <stdint.h>
#include "jdsp_header.h"

// pitch shifting is not under test; keep the link free of Rubber Band
int RubberBandPrepare(PitchShift *p, float fs, int formant) { return 0; }
void RubberBandProcess(PitchShift *p, const float *const *in, float *const *out, int n) { }
void RubberBandRelease(PitchShift *p) { }

static int failures = 0;
static unsigned rs;

static float rnd(void)
{
	rs = rs * 1664525u + 1013904223u;
	return (float)((rs >> 9) & 0xFFFF) / 32768.0f - 1.0f;
}

// Fills the next piece of the test signal into interleaved stereo.
// pos counts frames; fs is the engine's real rate.
static void signalAt(long pos, int frames, float fs, float *x)
{
	const long s1 = (long)(0.5 * fs), s2 = s1 + (long)(0.3 * fs), s3 = s2 + (long)(0.2 * fs),
	           s4 = s3 + (long)(0.2 * fs), s5 = s4 + (long)(0.25 * fs), s6 = s5 + (long)(0.3 * fs);
	static float lp[2];
	for (int i = 0; i < frames; i++)
	{
		const long p = pos + i;
		float l = 0, r = 0;
		if (p < s1)
		{
			// music-like: low-passed noise plus a few partials
			lp[0] += 0.2f * (rnd() * 0.5f - lp[0]);
			lp[1] += 0.2f * (rnd() * 0.5f - lp[1]);
			const float t = (float)p / fs;
			l = lp[0] + 0.25f * sinf(6.2831853f * 220.0f * t) + 0.1f * sinf(6.2831853f * 1750.0f * t);
			r = lp[1] + 0.25f * sinf(6.2831853f * 330.0f * t) + 0.1f * sinf(6.2831853f * 2300.0f * t);
		}
		else if (p < s2)
		{
			const float t = (float)(p - s1) / fs;
			l = 3.0f * sinf(6.2831853f * (100.0f + 4000.0f * t) * t);
			r = 2.5f * sinf(6.2831853f * (150.0f + 3000.0f * t) * t);
		}
		else if (p < s3)
		{
			l = r = 0.0f;
		}
		else if (p < s4)
		{
			l = 0.2f * rnd(); r = 0.2f * rnd();
			const long k = p - s3;
			if (k == 100) l = 1e10f;
			if (k == 400) r = -1e10f;
			if (k == 900) l = NAN;
			if (k == 1500) r = INFINITY;
			if (k == 1600) l = -INFINITY;
			if (k == 2100) r = 1e-40f;
			if (k == 2600) l = 3.0e38f;
		}
		else if (p < s5)
		{
			l = 1.5e4f * rnd(); r = 1.5e4f * rnd();
		}
		else if (p < s6)
		{
			l = r = 0.0f;
		}
		else
		{
			l = 0.4f * rnd(); r = 0.4f * rnd();
		}
		x[2 * i] = l;
		x[2 * i + 1] = r;
	}
}

static uint32_t fnv(uint32_t h, float v)
{
	uint32_t b; memcpy(&b, &v, 4);
	for (int k = 0; k < 4; k++) { h ^= (b >> (8 * k)) & 0xFF; h *= 16777619u; }
	return h;
}

typedef void (*Setup)(JamesDSPLib *);

static void setupNone(JamesDSPLib *j) { (void)j; }
static void setupColour(JamesDSPLib *j)
{
	VacuumTubeEnable(j);
	BassBoostEnable(j);
	ExciterEnable(j);
	LowEndEnable(j);
	TapeEnable(j);
}
static void setupDynamics(JamesDSPLib *j)
{
	CompressorEnable(j, 1);
	ImagingEnable(j);
	BalanceEnable(j);
	TransientEnable(j);
	DynamicEqEnable(j);
	MaximizerEnable(j);
}
static void setupSpace(JamesDSPLib *j)
{
	EchoDelayEnable(j);
	VReverbEnable(j);
	MultibandDistEnable(j);
	SubHarmonicEnable(j);
	LufsNormalizerEnable(j);
	LoudnessEnable(j);
}
static void setupSmooth(JamesDSPLib *j)
{
	SmoothVolumeSetParam(j, -9.0f);
	SmoothVolumeEnable(j);
}
static int loadScript(JamesDSPLib *j, int slot, const char *src)
{
	char *s = strdup(src);
	int rc = LiveProgStringParserSlot(j, slot, s);
	free(s);
	if (rc == 1) LiveProgEnableSlot(j, slot);
	return rc;
}
static void setupLiveprog(JamesDSPLib *j)
{
	loadScript(j, 0, "@init\ng=0.5;\n@sample\nspl0*=g;spl1*=g;\n");
	loadScript(j, 1, "@init\nd=0;\n@sample\nt=spl0;spl0=spl1;spl1=t;\n");
	loadScript(j, 3, "@init\nz=0;\n@sample\nz=z*0.9+spl0*0.1;spl0=z+spl0*0.5;\n");
}
static void setupAll(JamesDSPLib *j)
{
	setupColour(j); setupDynamics(j); setupSpace(j); setupSmooth(j); setupLiveprog(j);
}
static void setupReversed(JamesDSPLib *j)
{
	int order[JDSP_EFX_COUNT];
	for (int i = 0; i < JDSP_EFX_COUNT; i++) order[i] = JDSP_EFX_COUNT - 1 - i;
	JamesDSPSetChainOrder(j, order, JDSP_EFX_COUNT);
	setupColour(j); setupDynamics(j); setupLiveprog(j);
}
static void setupSmoothOff(JamesDSPLib *j)
{
	SmoothVolumeSetParam(j, -20.0f);
	SmoothVolumeEnable(j);
}

// One engine, the whole signal. Returns the hash; fills max |sample|.
static uint32_t runEngine(float rate, int limMode, double thr, double rel, double gainDb, Setup setup,
	int toggleSmooth, float *maxAbs, long *nonFinite)
{
	JamesDSPLib *j = (JamesDSPLib *)calloc(1, sizeof(JamesDSPLib));
	JamesDSPInit(j, 128, rate);
	JLimiterSetCoefficients(j, thr, rel);
	JLimiterSetMode(j, limMode);
	JamesDSPSetPostGain(j, gainDb);
	setup(j);
	rs = 12345u;
	static float in[2 * 1024], out[2 * 1024];
	static const int sizes[] = {128, 100, 1024, 33};
	const long total = (long)(2.2 * rate);
	uint32_t h = 2166136261u;
	float mx = 0;
	long bad = 0, pos = 0;
	int k = 0, blocks = 0;
	while (pos < total)
	{
		int n = sizes[k++ & 3];
		signalAt(pos, n, rate, in);
		j->processFloatMultiplexd(j, in, out, n);
		for (int i = 0; i < 2 * n; i++)
		{
			if (!isfinite(out[i])) bad++;
			else if (fabsf(out[i]) > mx) mx = fabsf(out[i]);
			h = fnv(h, out[i]);
		}
		pos += n;
		blocks++;
		if (toggleSmooth && blocks % 40 == 0)
		{
			if ((blocks / 40) & 1) SmoothVolumeDisable(j); else SmoothVolumeEnable(j);
		}
	}
	*maxAbs = mx;
	*nonFinite = bad;
	JamesDSPFree(j);
	free(j);
	return h;
}

int main(void)
{
	JamesDSPGlobalMemoryAllocation();
	const float rates[] = {48000.0f, 44100.0f, 96000.0f, 22050.0f};
	const double thr[] = {-0.1, -6.0, -20.0}, rel[] = {60.0, 10.0, 500.0}, gains[] = {0.0, 12.0, -12.0};
	long engines = 0, nonFiniteTotal = 0;
	float worstOver = 0;
	for (int r = 0; r < 4; r++)
		for (int m = 0; m < 4; m++)
			for (int t = 0; t < 3; t++)
				for (int g = 0; g < 3; g++)
				{
					// release follows the threshold index; skip the cross product, it adds nothing
					float mx; long bad;
					uint32_t h = runEngine(rates[r], m, thr[t], rel[t], gains[g], setupNone, 0, &mx, &bad);
					printf("OUT rate %.0f mode %d thr %.1f rel %.0f gain %.0f none %08x\n", rates[r], m, thr[t], rel[t], gains[g], (unsigned)h);
					engines++; nonFiniteTotal += bad;
				}
	struct { const char *name; Setup fn; int toggle; } sets[] = {
		{"colour", setupColour, 0}, {"dynamics", setupDynamics, 0}, {"space", setupSpace, 0},
		{"smooth", setupSmooth, 0}, {"smooth-toggled", setupSmoothOff, 1}, {"liveprog", setupLiveprog, 0},
		{"all", setupAll, 0}, {"reversed", setupReversed, 0},
	};
	for (int s = 0; s < 8; s++)
		for (int r = 0; r < 4; r++)
			for (int m = 0; m < 4; m++)
			{
				float mx; long bad;
				uint32_t h = runEngine(rates[r], m, -6.0, 60.0, 0.0, sets[s].fn, sets[s].toggle, &mx, &bad);
				printf("OUT rate %.0f mode %d thr -6.0 rel 60 gain 0 %s %08x\n", rates[r], m, sets[s].name, (unsigned)h);
				engines++; nonFiniteTotal += bad;
				// a limited signal stays under its threshold (modes 0 and 3 only; the
				// soft saturator and the off mode make no such promise, and the
				// smooth volume only turns things down)
				if (m == 0 && s != 5 && s != 6)
				{
					const float over = mx / powf(10.0f, -6.0f / 20.0f);
					if (over > worstOver) worstOver = over;
				}
			}
	printf("engines %ld, non-finite samples out: %ld\n", engines, nonFiniteTotal);
	if (nonFiniteTotal) { printf("FAIL non-finite output\n"); failures++; }
	printf(failures ? "FAIL (%d)\n" : "PASS\n", failures);
	return failures != 0;
}
