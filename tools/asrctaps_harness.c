// Does an engine created at a stream rate behave like one that was moved there?
//
//   NDK=$LOCALAPPDATA/Android/Sdk/ndk/<ver>/toolchains/llvm/prebuilt/windows-x86_64/bin
//   J=app/src/main/cpp/libjamesdsp/Main/libjamesdsp/jni/jamesdsp/jdsp
//   Compile every engine source (jdsp/*.c, Effects/**/*.c, generalDSP/*.c) with
//       $NDK/x86_64-linux-android29-clang -O2 -w -ffp-contract=off -fPIC -c
//   then
//   $NDK/x86_64-linux-android29-clang -O2 -w -I $J tools/asrctaps_harness.c \
//       <engine objects> -lm -llog -o tools/asrctaps_x86
//
// JamesDSPInit built the resampler with 64 taps per phase and
// JamesDSPSetSampleRate with 32, so the same 96 kHz stream was filtered
// differently, and cost twice as much, depending on how the engine got to that
// rate. Both apps create the engine at 48 kHz and move it, so the 32 is what
// ships.
//
// The check is an equivalence: all effects off, an engine created at the
// stream rate and one created at 48 kHz and moved to it must give the same
// bytes. The table is informational: how much of a tone the 1 to 2 resampler
// lets through at 32 and at 64 taps, in dB relative to a tone in the passband.
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <math.h>
#include "jdsp_header.h"
#include "Effects/eel2/numericSys/FilterDesign/polyphaseASRC.h"

// pitch shifting is not under test; keep the link free of Rubber Band
int RubberBandPrepare(PitchShift *p, float fs, int formant) { return 0; }
void RubberBandProcess(PitchShift *p, const float *const *in, float *const *out, int n) { }
void RubberBandRelease(PitchShift *p) { }
void setStdOutHandler(void *f, void *u) { (void)f; (void)u; }
int isStdOutHandlerSet(void) { return 0; }

#define N 2048
#define BLOCKS 12
static float in[N * 2], out[N * 2];

static void run(JamesDSPLib *d, float rate, float *dump)
{
	for (int b = 0; b < BLOCKS; b++)
	{
		for (int i = 0; i < N; i++)
		{
			const double t = (double)(b * N + i) / rate;
			in[2 * i] = 0.3f * (float)sin(2 * M_PI * 1000.0 * t) + 0.2f * (float)sin(2 * M_PI * 17000.0 * t);
			in[2 * i + 1] = 0.3f * (float)sin(2 * M_PI * 440.0 * t);
		}
		d->processFloatMultiplexd(d, in, out, N);
		memcpy(dump + (size_t)b * N * 2, out, N * 2 * sizeof(float));
	}
}

// Level of a tone after the decimating half of the resampler, relative to the
// level of a 1 kHz tone.
static double toneDb(int taps, double ratioNum, double ratioDen, double inRate, double freq)
{
	SRCResampler r;
	psrc_generate(&r, (unsigned)ratioNum, (unsigned)ratioDen, taps, 0.99, 1);
	const int len = 1 << 15;
	float *x = (float *)malloc(len * sizeof(float)), *y = (float *)malloc(len * sizeof(float));
	double ref = 0, lvl = 0;
	for (int pass = 0; pass < 2; pass++)
	{
		const double f = pass ? freq : 1000.0;
		for (int i = 0; i < len; i++) x[i] = (float)sin(2 * M_PI * f * i / inRate);
		psrc_free(&r);
		psrc_generate(&r, (unsigned)ratioNum, (unsigned)ratioDen, taps, 0.99, 1);
		const unsigned n = psrc_filt(&r, x, len, y);
		double e = 0;
		for (unsigned i = n / 2; i < n; i++) e += (double)y[i] * y[i];
		e = sqrt(e / (n - n / 2));
		if (pass) lvl = e; else ref = e;
	}
	psrc_free(&r);
	free(x);
	free(y);
	return 20 * log10((lvl + 1e-30) / ref);
}

int main(void)
{
	JamesDSPGlobalMemoryAllocation();
	int failures = 0;
	static const float rates[] = { 96000.0f, 192000.0f, 88200.0f, 32000.0f, 22050.0f };
	float *a = (float *)malloc((size_t)N * BLOCKS * 2 * sizeof(float));
	float *b = (float *)malloc((size_t)N * BLOCKS * 2 * sizeof(float));
	for (int r = 0; r < 5; r++)
	{
		JamesDSPLib *x = (JamesDSPLib *)malloc(sizeof(JamesDSPLib));
		JamesDSPLib *y = (JamesDSPLib *)malloc(sizeof(JamesDSPLib));
		JamesDSPInit(x, 128, rates[r]);
		JamesDSPInit(y, 128, 48000.0f);
		JamesDSPSetSampleRate(y, rates[r], 0);
		run(x, rates[r], a);
		run(y, rates[r], b);
		double worst = 0;
		for (size_t i = 0; i < (size_t)N * BLOCKS * 2; i++)
		{
			const double e = fabs((double)a[i] - (double)b[i]);
			if (!(e <= worst)) worst = e;
		}
		printf("%6.0f Hz: created there against created at 48 kHz and moved, max abs diff %.3g\n", rates[r], worst);
		if (worst != 0.0) { failures++; printf("FAIL: %.0f Hz differs\n", rates[r]); }
		JamesDSPFree(x); JamesDSPFree(y);
		free(x); free(y);
	}
	free(a); free(b);
	printf("1 to 2 decimation (96 kHz in), level against a 1 kHz tone:\n  tone    32 taps    64 taps\n");
	static const double tones[] = { 10000, 18000, 20000, 22000, 24000, 26000, 30000, 40000 };
	for (int i = 0; i < 8; i++)
		printf("  %5.0f  %7.1f dB %7.1f dB\n", tones[i], toneDb(32, 1, 2, 96000.0, tones[i]), toneDb(64, 1, 2, 96000.0, tones[i]));
	printf(failures ? "FAILED (%d)\n" : "PASS\n", failures);
	return failures != 0;
}
