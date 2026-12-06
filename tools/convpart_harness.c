// Do the plain FFT convolvers (FIR EQ, Graphic EQ, short crossfeed set) follow
// the callback size, and what does that cost or save?
//
//   NDK=$LOCALAPPDATA/Android/Sdk/ndk/<ver>/toolchains/llvm/prebuilt/windows-x86_64/bin
//   Compile every engine source (jdsp/*.c, Effects/**/*.c, generalDSP/*.c) with
//       $NDK/x86_64-linux-android29-clang -O2 -w -ffp-contract=off -fPIC -c
//   with the real jdspController.c, so the real mutex (no lockstub), then
//   $NDK/x86_64-linux-android29-clang -O2 -w -ffp-contract=off -I $J tools/convpart_harness.c \
//       <engine objects> -lm -llog -o tools/convpart_x86
//
// With no benchmark data (always in root mode, and by default in the app)
// the convolvers kept the block size the engine was created with: 4096 in the
// root HAL, 128 in the app. At 240 frames per callback the first costs four
// 8192-point transforms per call whatever the input length; at 4096 frames the
// second walks 64 segments for every 128 frames.
//
// Default run (no arguments), engine only:
//   null    an engine created at 4096 and one created at 256 give the same bytes
//           at 240-frame blocks once the first block has re-partitioned (the
//           convolvers are then identical, so the difference must be exactly 0)
//   lazy    a disabled EQ is not rebuilt, but is when it is switched on
//   hold    block sizes that jitter, or alternate far apart, do not make the
//           convolvers rebuild on every call
//   flags   the audio thread's re-partition never writes the enabled flags
//   asrc    at a rate the engine resamples, the partition follows the block it
//           will actually see
//
// Other modes, for numbers across builds (compile this file against each tree):
//   convpart_x86 design               how long a curve change or an impulse response load holds the engine lock
//   convpart_x86 perf                 ns per frame, init 4096 and 128, 240 and 4096 frames
//   convpart_x86 dump <file> <init> <n>   write output for a fixed signal
//   convpart_x86 diff <a> <b>         largest absolute difference between two dumps
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <math.h>
#include <time.h>
#include <pthread.h>
#include <unistd.h>
#include "jdsp_header.h"

// pitch shifting is not under test; keep the link free of Rubber Band
int RubberBandPrepare(PitchShift *p, float fs, int formant) { return 0; }
void RubberBandProcess(PitchShift *p, const float *const *in, float *const *out, int n) { }
void RubberBandRelease(PitchShift *p) { }
void setStdOutHandler(void *f, void *u) { (void)f; (void)u; }
int isStdOutHandlerSet(void) { return 0; }

static int failures = 0;
#define CHECK(cond, ...) do { if (!(cond)) { failures++; printf("FAIL: " __VA_ARGS__); printf("\n"); } } while (0)

static const double FREQ[15] = { 25, 40, 63, 100, 160, 250, 400, 630, 1000, 1600, 2500, 4000, 6300, 10000, 16000 };
static const double GAIN[15] = { 5, 4, 3, 1, -1, -2, 0, 2, 4, 3, 0, -3, -4, 1, 3 };

#define MAXN 16384
static float inbuf[MAXN * 2], outbuf[MAXN * 2];

static double now(void)
{
	struct timespec t;
	clock_gettime(CLOCK_MONOTONIC, &t);
	return t.tv_sec + t.tv_nsec * 1e-9;
}
// Music-like: noise plus a few sines, deterministic.
static void fillInput(size_t n, long pos)
{
	for (size_t i = 0; i < n; i++)
	{
		// A hash of the position, so every engine sees the same signal
		// whatever block sizes it was fed in.
		unsigned s = (unsigned)(pos + (long)i) * 2654435761u + 12345u;
		s ^= s >> 15; s *= 2246822519u; s ^= s >> 13;
		const double t = (double)(pos + (long)i) / 48000.0;
		const float noise = 0.2f * ((float)((s >> 9) & 0xFFFF) / 32768.0f - 1.0f);
		inbuf[2 * i] = noise + 0.2f * (float)sin(2 * M_PI * 220.0 * t) + 0.1f * (float)sin(2 * M_PI * 3100.0 * t);
		inbuf[2 * i + 1] = 0.8f * noise + 0.2f * (float)sin(2 * M_PI * 330.0 * t);
	}
}
static JamesDSPLib *make(int initN, float fs)
{
	JamesDSPLib *d = (JamesDSPLib *)malloc(sizeof(JamesDSPLib));
	JamesDSPInit(d, initN, fs);
	return d;
}
enum { FX_FIR = 1, FX_GEQ = 2, FX_XF = 4 };
static void setup(JamesDSPLib *d, int fx)
{
	if (fx & FX_FIR)
	{
		double f[15], g[15];
		memcpy(f, FREQ, sizeof(f));
		memcpy(g, GAIN, sizeof(g));
		MultimodalEqualizerAxisInterpolation(d, 0, 0, f, g);
		MultimodalEqualizerEnable(d, 1);
	}
	if (fx & FX_GEQ)
	{
		ArbitraryResponseEqualizerStringParser(d, "GraphicEQ: 100 6; 1000 -3; 8000 2");
		ArbitraryResponseEqualizerEnable(d, 1);
	}
	if (fx & FX_XF)
	{
		CrossfeedChangeMode(d, 3);
		CrossfeedEnable(d, 1);
	}
}
static void destroy(JamesDSPLib *d)
{
	JamesDSPFree(d);
	free(d);
}
// Runs blocks of n frames, returns the largest absolute difference against ref
// (when given) and appends the output to dump (when given).
static double run(JamesDSPLib *d, size_t n, int blocks, long *pos, float *dump, float *ref)
{
	double worst = 0;
	for (int b = 0; b < blocks; b++)
	{
		fillInput(n, *pos);
		d->processFloatMultiplexd(d, inbuf, outbuf, n);
		if (dump) memcpy(dump + (size_t)b * n * 2, outbuf, n * 2 * sizeof(float));
		if (ref)
			for (size_t i = 0; i < n * 2; i++)
			{
				const double e = fabs((double)outbuf[i] - (double)ref[(size_t)b * n * 2 + i]);
				if (e > worst || e != e) worst = e != e ? 1e30 : e;
			}
		*pos += (long)n;
	}
	return worst;
}

static void testNull(void)
{
	const int N = 240, B = 60;
	float *a = (float *)malloc((size_t)N * B * 2 * sizeof(float));
	static const int combos[] = { FX_FIR, FX_GEQ, FX_XF, FX_FIR | FX_GEQ | FX_XF };
	for (int c = 0; c < 4; c++)
	{
		JamesDSPLib *x = make(4096, 48000.0f), *y = make(256, 48000.0f);
		setup(x, combos[c]);
		setup(y, combos[c]);
		long px = 0, py = 0;
		run(x, N, B, &px, a, 0);
		const double diff = run(y, N, B, &py, 0, a);
		printf("null fx=%d: init 4096 against init 256, 240-frame blocks, max abs diff %.3g\n", combos[c], diff);
		CHECK(diff == 0.0, "fx=%d differs by %g", combos[c], diff);
		if (combos[c] & FX_FIR)
			CHECK(x->mEQ.conv._blockSize == 256, "FIR EQ stayed at %u", x->mEQ.conv._blockSize);
		if (combos[c] & FX_GEQ)
			CHECK(x->arbMag.conv._blockSize == 256, "Graphic EQ stayed at %u", x->arbMag.conv._blockSize);
		if (combos[c] & FX_XF)
			CHECK(x->advXF.conv[1] && x->advXF.conv[1]->_blockSize == 256, "crossfeed stayed at %u", x->advXF.conv[1] ? x->advXF.conv[1]->_blockSize : 0);
		destroy(x);
		destroy(y);
	}
	// The app: created at 128, real callbacks of 4096 frames.
	{
		const int N2 = 4096, B2 = 8;
		float *a2 = (float *)malloc((size_t)N2 * B2 * 2 * sizeof(float));
		JamesDSPLib *x = make(128, 48000.0f), *y = make(4096, 48000.0f);
		setup(x, FX_FIR | FX_GEQ | FX_XF);
		setup(y, FX_FIR | FX_GEQ | FX_XF);
		long px = 0, py = 0;
		run(x, N2, B2, &px, a2, 0);
		const double diff = run(y, N2, B2, &py, 0, a2);
		printf("null app: init 128 against init 4096, 4096-frame blocks, max abs diff %.3g\n", diff);
		CHECK(diff == 0.0, "app case differs by %g", diff);
		CHECK(x->mEQ.conv._blockSize == 4096, "FIR EQ at %u", x->mEQ.conv._blockSize);
		destroy(x);
		destroy(y);
		free(a2);
	}
	free(a);
}

// A disabled effect keeps its convolver until it is switched on, and then
// matches an engine that was at the right size from the start.
static void testLazy(void)
{
	const int N = 240, B = 20;
	float *a = (float *)malloc((size_t)N * B * 2 * sizeof(float));
	JamesDSPLib *x = make(4096, 48000.0f), *y = make(256, 48000.0f);
	long px = 0, py = 0;
	// Curves go in while disabled, as when settings arrive before the effect is on.
	{
		double f[15], g[15];
		memcpy(f, FREQ, sizeof(f));
		memcpy(g, GAIN, sizeof(g));
		MultimodalEqualizerAxisInterpolation(x, 0, 0, f, g);
		MultimodalEqualizerAxisInterpolation(y, 0, 0, f, g);
		ArbitraryResponseEqualizerStringParser(x, "GraphicEQ: 100 6; 1000 -3; 8000 2");
		ArbitraryResponseEqualizerStringParser(y, "GraphicEQ: 100 6; 1000 -3; 8000 2");
	}
	run(x, N, 5, &px, 0, 0);
	run(y, N, 5, &py, 0, 0);
	printf("lazy: disabled EQs sit at %u / %u after 5 blocks\n", x->mEQ.conv._blockSize, x->arbMag.conv._blockSize);
	CHECK(x->mEQ.conv._blockSize == 4096 && x->arbMag.conv._blockSize == 4096, "disabled EQs were rebuilt");
	MultimodalEqualizerEnable(x, 1);
	MultimodalEqualizerEnable(y, 1);
	ArbitraryResponseEqualizerEnable(x, 1);
	ArbitraryResponseEqualizerEnable(y, 1);
	CHECK(x->mEQ.conv._blockSize == 256 && x->arbMag.conv._blockSize == 256, "enable did not re-partition: %u / %u", x->mEQ.conv._blockSize, x->arbMag.conv._blockSize);
	run(x, N, B, &px, a, 0);
	const double diff = run(y, N, B, &py, 0, a);
	printf("lazy: after enabling, max abs diff %.3g\n", diff);
	CHECK(diff == 0.0, "lazy case differs by %g", diff);
	destroy(x);
	destroy(y);

	// Crossfeed switched to an HRTF mode only after the block size changed.
	x = make(4096, 48000.0f);
	y = make(256, 48000.0f);
	px = py = 0;
	CrossfeedChangeMode(x, 0);
	CrossfeedChangeMode(y, 0);
	CrossfeedEnable(x, 1);
	CrossfeedEnable(y, 1);
	run(x, N, 5, &px, 0, 0);
	run(y, N, 5, &py, 0, 0);
	CrossfeedChangeMode(x, 3);
	CrossfeedChangeMode(y, 3);
	CHECK(x->advXF.conv[1] && x->advXF.conv[1]->_blockSize == 256, "mode change left the crossfeed at %u", x->advXF.conv[1] ? x->advXF.conv[1]->_blockSize : 0);
	run(x, N, B, &px, a, 0);
	const double d2 = run(y, N, B, &py, 0, a);
	printf("lazy: crossfeed mode change after the size change, max abs diff %.3g\n", d2);
	CHECK(d2 == 0.0, "crossfeed mode case differs by %g", d2);
	destroy(x);
	destroy(y);
	free(a);
}

// How often does the FIR EQ convolver change partition for a given pattern of
// block sizes?
static int countChanges(int initN, const int *sizes, int count, int rounds, unsigned *last, float fs)
{
	JamesDSPLib *d = make(initN, fs);
	setup(d, FX_FIR | FX_GEQ | FX_XF);
	long pos = 0;
	int changes = 0;
	unsigned prev = d->mEQ.conv._blockSize;
	for (int r = 0; r < rounds; r++)
		for (int k = 0; k < count; k++)
		{
			run(d, (size_t)sizes[k], 1, &pos, 0, 0);
			if (d->mEQ.conv._blockSize != prev)
			{
				changes++;
				prev = d->mEQ.conv._blockSize;
			}
		}
	*last = prev;
	destroy(d);
	return changes;
}
static void testHold(void)
{
	unsigned last;
	static const int steady[] = { 240 };
	static const int mild[] = { 240, 480 };
	static const int vendor[] = { 192, 960 };
	static const int wild[] = { 64, 960 };
	static const int tight[] = { 250, 262, 256, 251 };
	int c;
	c = countChanges(4096, steady, 1, 300, &last, 48000.0f);
	printf("hold: steady 240 from 4096: %d change(s), ends at %u\n", c, last);
	CHECK(c == 1 && last == 256, "steady gave %d changes, %u", c, last);
	c = countChanges(4096, mild, 2, 150, &last, 48000.0f);
	printf("hold: 240/480 alternating: %d change(s), ends at %u\n", c, last);
	CHECK(c <= 2 && last == 512, "mild gave %d changes, %u", c, last);
	c = countChanges(4096, vendor, 2, 150, &last, 48000.0f);
	printf("hold: 192/960 alternating: %d change(s), ends at %u\n", c, last);
	CHECK(c <= 2 && last == 1024, "vendor gave %d changes, %u", c, last);
	c = countChanges(4096, wild, 2, 150, &last, 48000.0f);
	printf("hold: 64/960 alternating: %d change(s), ends at %u\n", c, last);
	CHECK(c <= 3, "wild gave %d changes", c);
	c = countChanges(4096, tight, 4, 100, &last, 48000.0f);
	printf("hold: 250..262 jitter: %d change(s), ends at %u\n", c, last);
	CHECK(c <= 2, "jitter gave %d changes", c);
	c = countChanges(128, steady, 1, 100, &last, 48000.0f);
	CHECK(c == 1 && last == 256, "app start gave %d changes, %u", c, last);
}
static void testAsrc(void)
{
	// 96 kHz engine runs at 48 kHz inside: 960 callback frames are 480 inside.
	static const int s[] = { 960 };
	unsigned last;
	const int c = countChanges(4096, s, 1, 100, &last, 96000.0f);
	printf("asrc: 96 kHz, 960-frame callbacks: %d change(s), ends at %u\n", c, last);
	CHECK(last == 512, "asrc partition %u", last);
}


// The audio thread's re-partition must never write the effects' enabled flags:
// the settings thread clears them without the lock, and a write back after
// that leaves the effect filtering while the app says it is off.
static JamesDSPLib *dr;
static volatile int dstop = 0;
static void *dAudio(void *a)
{
	(void)a;
	static float di[4096 * 2], dob[4096 * 2];
	for (long k = 0; !dstop; k++)
	{
		const size_t n = (k & 1) ? 2048 : 64;
		dr->convBlockTime = 0.0; // as if the hold had long passed: rebuild on every block
		for (size_t i = 0; i < n * 2; i++) di[i] = 0.1f * (float)sin(0.01 * (double)(k + (long)i));
		dr->processFloatMultiplexd(dr, di, dob, n);
	}
	return 0;
}
static int testDisableRace(void)
{
	int violations = 0, rounds = 0;
	dr = make(4096, 48000.0f);
	setup(dr, FX_FIR | FX_GEQ);
	pthread_t t;
	pthread_create(&t, 0, dAudio, 0);
	const double end = now() + 2.0;
	while (now() < end)
	{
		MultimodalEqualizerEnable(dr, 1);
		ArbitraryResponseEqualizerEnable(dr, 1);
		usleep(1500); // the audio thread sees them on and starts a rebuild
		MultimodalEqualizerDisable(dr);
		ArbitraryResponseEqualizerDisable(dr);
		usleep(8000); // let that rebuild finish
		if (dr->equalizerEnabled || dr->arbitraryMagEnabled) violations++;
		rounds++;
	}
	dstop = 1;
	pthread_join(t, 0);
	printf("disable race: %d rounds, %d where an effect came back on\n", rounds, violations);
	CHECK(violations == 0, "the audio thread switched an effect back on %d times", violations);
	destroy(dr);
	return violations;
}

// A convolver pair whose two halves disagree on the partition must be loaded in
// full, not refreshed in place (which writes the new segments into the live
// convolver by the scratch one's layout).
static void testPair(void)
{
	JamesDSPLib *d = make(4096, 48000.0f);
	setup(d, FX_FIR | FX_GEQ);
	float *delta = (float *)calloc(16384, sizeof(float));
	delta[0] = 1.0f;
	FFTConvolver2x2Free(&d->mEQ.conv);
	FFTConvolver2x2LoadImpulseResponse(&d->mEQ.conv, 512, delta, delta, d->mEQ.instance.filterLen);
	FFTConvolver2x2Free(&d->arbMag.conv);
	FFTConvolver2x2LoadImpulseResponse(&d->arbMag.conv, 512, delta, delta, d->arbMag.instance.filterLen);
	CHECK(d->mEQ.conv._blockSize != d->mEQ.instance.convState._blockSize, "test set-up did not split the FIR EQ pair");
	double f[15], g[15];
	memcpy(f, FREQ, sizeof(f));
	memcpy(g, GAIN, sizeof(g));
	MultimodalEqualizerAxisInterpolation(d, 0, 0, f, g);
	ArbitraryResponseEqualizerStringParser(d, "GraphicEQ: 100 6; 1000 -3; 8000 2");
	printf("pair: after a curve change the FIR EQ pair is %u / %u, the graphic EQ pair %u / %u\n",
		d->mEQ.instance.convState._blockSize, d->mEQ.conv._blockSize,
		d->arbMag.instance.convState._blockSize, d->arbMag.conv._blockSize);
	CHECK(d->mEQ.conv._blockSize == d->mEQ.instance.convState._blockSize && d->mEQ.conv._segCount == d->mEQ.instance.convState._segCount, "FIR EQ pair still split");
	CHECK(d->arbMag.conv._blockSize == d->arbMag.instance.convState._blockSize && d->arbMag.conv._segCount == d->arbMag.instance.convState._segCount, "graphic EQ pair still split");
	free(delta);
	destroy(d);
}

static void perf(void)
{
	static const int inits[] = { 4096, 128 };
	static const int ns[] = { 240, 4096 };
	for (int i = 0; i < 2; i++)
		for (int j = 0; j < 2; j++)
		{
			double t[2];
			for (int fir = 0; fir < 2; fir++)
			{
				JamesDSPLib *d = make(inits[i], 48000.0f);
				if (fir) setup(d, FX_FIR);
				long pos = 0;
				run(d, (size_t)ns[j], 8, &pos, 0, 0); // settle, and take the first-block rebuild out of the timing
				const int blocks = ns[j] == 240 ? 3000 : 200;
				double best = 1e30;
				for (int rep = 0; rep < 5; rep++)
				{
					const double t0 = now();
					run(d, (size_t)ns[j], blocks, &pos, 0, 0);
					const double dt = now() - t0;
					if (dt < best) best = dt;
				}
				t[fir] = best * 1e9 / ((double)blocks * ns[j]);
				destroy(d);
			}
			printf("perf init=%-4d n=%-4d  chain only %7.1f ns/frame, FIR EQ on %7.1f ns/frame, EQ cost %7.1f ns/frame\n",
				inits[i], ns[j], t[0], t[1], t[1] - t[0]);
		}
}

// How long each of these holds the engine lock (they run entirely under it).
static void design(void)
{
	JamesDSPLib *d = make(4096, 48000.0f);
	long pos = 0;
	run(d, 240, 8, &pos, 0, 0);
	double geq = 1e30, fir = 1e30, ir = 1e30;
	static float imp[96000 * 2];
	for (int i = 0; i < 96000; i++)
	{
		const float e = expf(-(float)i / 24000.0f);
		imp[2 * i] = e * (float)sin(0.3 * i) * 0.01f;
		imp[2 * i + 1] = e * (float)sin(0.31 * i) * 0.01f;
	}
	for (int rep = 0; rep < 9; rep++)
	{
		double t0 = now();
		ArbitraryResponseEqualizerStringParser(d, rep & 1 ? "GraphicEQ: 100 6; 1000 -3; 8000 2" : "GraphicEQ: 100 -2; 1000 4; 8000 -6");
		double t1 = now();
		double f[15], g[15];
		memcpy(f, FREQ, sizeof(f));
		for (int i = 0; i < 15; i++) g[i] = ((rep + i) % 7) - 3.0;
		MultimodalEqualizerAxisInterpolation(d, 0, 0, f, g);
		double t2 = now();
		Convolver1DLoadImpulseResponse(d, imp, 2, 96000, 1);
		double t3 = now();
		if (t1 - t0 < geq) geq = t1 - t0;
		if (t2 - t1 < fir) fir = t2 - t1;
		if (t3 - t2 < ir) ir = t3 - t2;
	}
	printf("lock hold (best of 9, x86): graphic EQ curve %.2f ms, FIR EQ curve %.2f ms, 2 s stereo impulse response %.2f ms\n", geq * 1e3, fir * 1e3, ir * 1e3);
	destroy(d);
}
static int dump(const char *path, int initN, int n)
{
	const int B = 100;
	float *buf = (float *)malloc((size_t)n * B * 2 * sizeof(float));
	JamesDSPLib *d = make(initN, 48000.0f);
	setup(d, FX_FIR | FX_GEQ | FX_XF);
	long pos = 0;
	run(d, (size_t)n, B, &pos, buf, 0);
	FILE *f = fopen(path, "wb");
	if (!f) return 1;
	fwrite(buf, sizeof(float), (size_t)n * B * 2, f);
	fclose(f);
	destroy(d);
	free(buf);
	return 0;
}
static int diffFiles(const char *pa, const char *pb)
{
	FILE *fa = fopen(pa, "rb"), *fb = fopen(pb, "rb");
	if (!fa || !fb) return 1;
	double worst = 0, peak = 0;
	float x, y;
	long n = 0;
	while (fread(&x, 4, 1, fa) == 1 && fread(&y, 4, 1, fb) == 1)
	{
		const double e = fabs((double)x - (double)y);
		if (e > worst) worst = e;
		if (fabs(x) > peak) peak = fabs(x);
		n++;
	}
	printf("%ld samples, peak %.4f, max abs diff %.3g (%.1f dB below peak)\n", n, peak, worst, worst > 0 ? 20 * log10(worst / peak) : -999.0);
	fclose(fa);
	fclose(fb);
	return 0;
}

int main(int argc, char **argv)
{
	JamesDSPGlobalMemoryAllocation();
	if (argc >= 2 && !strcmp(argv[1], "perf")) { perf(); return 0; }
	if (argc >= 2 && !strcmp(argv[1], "design")) { design(); return 0; }
	if (argc >= 5 && !strcmp(argv[1], "dump")) return dump(argv[2], atoi(argv[3]), atoi(argv[4]));
	if (argc >= 4 && !strcmp(argv[1], "diff")) return diffFiles(argv[2], argv[3]);
	testNull();
	testLazy();
	testHold();
	testAsrc();
	testDisableRace();
	testPair();
	if (failures)
	{
		printf("FAILED (%d failure%s)\n", failures, failures == 1 ? "" : "s");
		return 1;
	}
	printf("PASS\n");
	return 0;
}
