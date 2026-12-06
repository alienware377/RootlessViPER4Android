// Does the polyphase resampler still produce the very same bytes?
//
// The stereo dot product used to add every tap into the output buffer through
// a pointer, and the history shift moved one float at a time. Now the sums are
// kept in locals and stored once, and the shift uses memmove. The order of the
// additions is unchanged, so every output must be too. This runs the previous
// functions (copied below, untouched) and the engine's own side by side on the
// same filters and signals and compares outputs and filter state bit for bit.
//
//   NDK=$LOCALAPPDATA/Android/Sdk/ndk/<ver>/toolchains/llvm/prebuilt/windows-x86_64/bin
//   J=app/src/main/cpp/libjamesdsp/Main/libjamesdsp/jni/jamesdsp/jdsp
//   $NDK/aarch64-linux-android29-clang -O2 -w -ffp-contract=on -I $J \
//       tools/asrcexact_harness.c $J/Effects/eel2/numericSys/FilterDesign/polyphaseASRC.c \
//       -Wl,--unresolved-symbols=ignore-all -lm -o asrcexact
//
// Filters are designed linear phase here; the minimum phase design is a
// different set of coefficients through the same arithmetic, and needs the FFT
// code linked in. -ffp-contract=on is what the app is built with, so a fused
// multiply-add lands where it does in the shipped library. Run it at
// -ffp-contract=off as well; both must pass.
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <math.h>
#include <time.h>
#include "Effects/eel2/numericSys/FilterDesign/polyphaseASRC.h"

#define MAXIN 8192
#define MAXOUT 20000

/* ---- the functions as they were before the change ------------------------ */

/* The shipped code accumulated through memory, which the compiler leaves as a
   scalar chain of fused multiply-adds. Left alone, a newer compiler may
   vectorise this copy into separate multiplies and adds, which rounds
   differently and would not be a copy of what shipped. The loops below are
   pinned scalar to stay faithful. */

static void refDotStereo(float* a, unsigned int a_length, float* history1, float* history2, float* b1, float* b2, unsigned int b_last_index, float *dotprod1, float *dotprod2)
{
	*dotprod1 = 0.0f;
	*dotprod2 = 0.0f;
	unsigned int i = 0;
	if (a_length > b_last_index)
	{
#pragma clang loop vectorize(disable) interleave(disable)
		for (; i < (a_length - b_last_index - 1); i++)
		{
			*dotprod1 += a[i] * history1[b_last_index + i];
			*dotprod2 += a[i] * history2[b_last_index + i];
		}
	}
#pragma clang loop vectorize(disable) interleave(disable)
	for (; i < a_length; i++)
	{
		*dotprod1 += a[i] * b1[(i + 1UL + b_last_index) - a_length];
		*dotprod2 += a[i] * b2[(i + 1UL + b_last_index) - a_length];
	}
}
static void refShiftinStereo(float* a1, float* a2, int a_length, float* b1, float* b2, int b_length)
{
	if (b_length > a_length)
	{
		memcpy(a1, &b1[b_length - a_length], a_length * sizeof(float));
		memcpy(a2, &b2[b_length - a_length], a_length * sizeof(float));
	}
	else
	{
		for (int i = 0; i < (a_length - b_length); i++)
		{
			a1[i] = a1[i + b_length];
			a2[i] = a2[i + b_length];
		}
		for (int i = 0; i < b_length; i++)
		{
			a1[i + a_length - b_length] = b1[i];
			a2[i + a_length - b_length] = b2[i];
		}
	}
}
static unsigned int refFiltStereo(SRCResampler *filter[2], float *x1, float *x2, unsigned int count, float *y1, float *y2)
{
	unsigned int phase = filter[0]->phase_index;
	unsigned int i = filter[0]->input_deficit;
	unsigned int output_length = 0;
	while (i < count)
	{
		refDotStereo(&filter[0]->pfb[phase * filter[0]->taps_per_phase], filter[0]->taps_per_phase, filter[0]->history, filter[1]->history, x1, x2, i, &y1[output_length], &y2[output_length]);
		output_length++;
		i += (phase + filter[0]->decimation) / filter[0]->interpolation;
		phase = (phase + filter[0]->phase_index_step) % filter[0]->interpolation;
	}
	filter[0]->input_deficit = i - count;
	filter[0]->phase_index = phase;
	refShiftinStereo(filter[0]->history, filter[1]->history, filter[0]->history_length, x1, x2, count);
	return output_length;
}

/* ---- the harness ---------------------------------------------------------- */

static float srcL[MAXIN], srcR[MAXIN];
static float refInL[MAXIN], refInR[MAXIN], newInL[MAXIN], newInR[MAXIN];
static float refOutL[MAXOUT], refOutR[MAXOUT], newOutL[MAXOUT], newOutR[MAXOUT];
static unsigned rng = 31337u;
static int failures = 0;
static long samplesRun = 0;

static float uni(void)
{
	rng = rng * 1664525u + 1013904223u;
	return (float)((rng >> 8) & 0xFFFF) / 32768.0f - 1.0f;
}

enum { SIG_MUSIC, SIG_SINE, SIG_BURST_SILENCE, SIG_FULLSCALE, SIG_TINY, SIG_COUNT };
static const char *kSigName[] = { "music-like noise", "sines", "loud then silence", "full scale", "tiny and denormal" };

static void makeBlock(int sig, long pos, int n)
{
	for (int i = 0; i < n; i++)
	{
		const long t = pos + i;
		float a, b;
		switch (sig)
		{
		case SIG_MUSIC:
		{
			const float env = ((t / 5000) % 3 == 1) ? 0.7f : 0.05f;
			a = env * uni();
			b = env * uni();
			break;
		}
		case SIG_SINE:
			a = 0.5f * (float)sin(2.0 * M_PI * 440.0 * (double)t / 96000.0);
			b = 0.4f * (float)sin(2.0 * M_PI * 9000.0 * (double)t / 96000.0);
			break;
		case SIG_BURST_SILENCE:
			a = (t % 40000) < 12000 ? 0.9f * uni() : 0.0f;
			b = (t % 40000) < 12000 ? 0.9f * uni() : 0.0f;
			break;
		case SIG_FULLSCALE:
			a = (t & 1) ? 1.0f : -1.0f;
			b = uni() > 0.0f ? 1.0f : -1.0f;
			break;
		default:
			a = 1e-30f * uni();
			b = (t % 777 == 0) ? 1e-8f : 1e-39f * uni();
			break;
		}
		srcL[i] = a;
		srcR[i] = b;
	}
}

static int sameFilter(const SRCResampler *a, const SRCResampler *b)
{
	return a->phase_index == b->phase_index && a->input_deficit == b->input_deficit &&
	       a->history_length == b->history_length &&
	       !memcmp(a->history, b->history, a->history_length * sizeof(float));
}

/* Block sizes cover one frame, shorter than the history, equal to it, longer. */
static const int kSizes[] = { 1, 5, 31, 32, 33, 63, 64, 65, 200, 480, 1024, 4096, 17, 3 };
#define NSIZES ((int)(sizeof(kSizes) / sizeof(kSizes[0])))

static void runCase(unsigned interp, unsigned decim, int taps, int sig)
{
	SRCResampler gen[2], ref[2], cur[2];
	psrc_generate(&gen[0], interp, decim, taps, 0.99, 0);
	psrc_clone(&ref[0], &gen[0]); psrc_clone(&ref[1], &gen[0]);
	psrc_clone(&cur[0], &gen[0]); psrc_clone(&cur[1], &gen[0]);
	SRCResampler *refP[2] = { &ref[0], &ref[1] };
	SRCResampler *curP[2] = { &cur[0], &cur[1] };
	long pos = 0, total = 0;
	int ok = 1, blocks = 0;
	while (total < 150000 && ok)
	{
		const int n = kSizes[blocks % NSIZES];
		makeBlock(sig, pos, n);
		memcpy(refInL, srcL, n * sizeof(float)); memcpy(refInR, srcR, n * sizeof(float));
		memcpy(newInL, srcL, n * sizeof(float)); memcpy(newInR, srcR, n * sizeof(float));
		memset(refOutL, 0xA5, sizeof(refOutL)); memset(refOutR, 0xA5, sizeof(refOutR));
		memset(newOutL, 0xA5, sizeof(newOutL)); memset(newOutR, 0xA5, sizeof(newOutR));
		const unsigned a = refFiltStereo(refP, refInL, refInR, (unsigned)n, refOutL, refOutR);
		const unsigned b = psrc_filt_stereo(curP, newInL, newInR, (unsigned)n, newOutL, newOutR);
		if (a != b || memcmp(refOutL, newOutL, sizeof(refOutL)) || memcmp(refOutR, newOutR, sizeof(refOutR)) ||
		    memcmp(refInL, newInL, n * sizeof(float)) || memcmp(refInR, newInR, n * sizeof(float)) ||
		    !sameFilter(&ref[0], &cur[0]) || !sameFilter(&ref[1], &cur[1]))
			ok = 0;
		pos += n; total += n; blocks++;
	}
	samplesRun += total;
	if (!ok)
	{
		printf("  %u/%u, %d taps, %-20s DIFFERENT\n", interp, decim, taps, kSigName[sig]);
		failures++;
	}
	for (int c = 0; c < 2; c++) { psrc_free(&ref[c]); psrc_free(&cur[c]); }
	psrc_free(&gen[0]);
}

static double nowNs(void)
{
	struct timespec ts;
	clock_gettime(CLOCK_MONOTONIC, &ts);
	return (double)ts.tv_sec * 1e9 + (double)ts.tv_nsec;
}

static void timing(unsigned interp, unsigned decim, int taps)
{
	SRCResampler gen, ref[2], cur[2];
	psrc_generate(&gen, interp, decim, taps, 0.99, 0);
	psrc_clone(&ref[0], &gen); psrc_clone(&ref[1], &gen);
	psrc_clone(&cur[0], &gen); psrc_clone(&cur[1], &gen);
	SRCResampler *refP[2] = { &ref[0], &ref[1] };
	SRCResampler *curP[2] = { &cur[0], &cur[1] };
	const int n = 2048, loops = 1500;
	makeBlock(SIG_MUSIC, 0, n);
	double bestRef = 1e30, bestNew = 1e30;
	for (int rep = 0; rep < 5; rep++)
	{
		double t0 = nowNs();
		for (int i = 0; i < loops; i++)
			refFiltStereo(refP, srcL, srcR, (unsigned)n, refOutL, refOutR);
		double t1 = nowNs();
		for (int i = 0; i < loops; i++)
			psrc_filt_stereo(curP, srcL, srcR, (unsigned)n, newOutL, newOutR);
		double t2 = nowNs();
		if (t1 - t0 < bestRef) bestRef = t1 - t0;
		if (t2 - t1 < bestNew) bestNew = t2 - t1;
	}
	const double per = (double)n * loops;
	printf("cost, %u/%u, %d taps, per input frame: before %.1f ns, now %.1f ns (%.2fx)\n",
	       interp, decim, taps, bestRef / per, bestNew / per, bestRef / bestNew);
}

int main(void)
{
	printf("== polyphase resampler: before and after, byte for byte ==\n");
	/* interpolation / decimation: 96k and 192k and 88.2k down to 48k or 44.1k,
	   and the way back, plus a few odd ratios. */
	static const unsigned ratios[][2] = { {1, 2}, {1, 4}, {2, 1}, {4, 1}, {160, 147}, {147, 160},
	                                      {147, 320}, {320, 147}, {3, 2}, {2, 3}, {1, 1}, {1, 8} };
	static const int tapCounts[] = { 32, 64 };
	for (size_t r = 0; r < sizeof(ratios) / sizeof(ratios[0]); r++)
		for (int t = 0; t < 2; t++)
			for (int sig = 0; sig < SIG_COUNT; sig++)
				runCase(ratios[r][0], ratios[r][1], tapCounts[t], sig);
	printf("%ld samples per channel compared in total\n\n", samplesRun);
	timing(1, 2, 64);
	timing(1, 4, 32);
	timing(160, 147, 64);
	printf("%s\n", failures ? "FAIL" : "PASS");
	return failures ? 1 : 0;
}
