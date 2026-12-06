// Does the dynamic EQ still produce the very same bytes?
//
// The follower used to turn its envelope into a gain target on every sample,
// though the target is only read when the coefficients are redesigned (every
// 32nd sample). Now it is worked out on that sample only. Nothing audible may
// move, so this runs the previous process loop (copied below, untouched) and
// the engine's own side by side on the same signals and compares every output
// sample and every filter state bit for bit.
//
//   NDK=$LOCALAPPDATA/Android/Sdk/ndk/<ver>/toolchains/llvm/prebuilt/windows-x86_64/bin
//   J=app/src/main/cpp/libjamesdsp/Main/libjamesdsp/jni/jamesdsp/jdsp
//   $NDK/aarch64-linux-android29-clang -O2 -w -ffp-contract=on -I $J \
//       tools/dyneqexact_harness.c $J/Effects/dynamicEq.c tools/lockstub.c -lm -o dyneqexact
//
// -ffp-contract=on is what the app is built with (clang's default), so a fused
// multiply-add lands exactly where it does in the shipped library. Run it at
// -ffp-contract=off as well; both must pass.
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <math.h>
#include <time.h>
#include "jdsp_header.h"

#ifndef M_PI
#define M_PI 3.14159265358979323846
#endif

#define DYNEQ_REDESIGN 32
#define DYNEQ_EPS_DB 0.02f
#define MAXN 4096

/* ---- the process loop as it was before the change ------------------------ */

static void refDesignPeaking(DynEqBand *b, float fs, float gainDb)
{
	const double A = pow(10.0, (double)gainDb / 40.0);
	const double w0 = 2.0 * M_PI * (double)b->freq / (double)fs;
	const double q = b->q < 0.05f ? 0.05 : (double)b->q;
	const double alpha = sin(w0) / (2.0 * q);
	const double a0 = 1.0 + alpha / A;
	b->b0 = (float)((1.0 + alpha * A) / a0);
	b->b1 = (float)((-2.0 * cos(w0)) / a0);
	b->b2 = (float)((1.0 - alpha * A) / a0);
	b->a1 = (float)((-2.0 * cos(w0)) / a0);
	b->a2 = (float)((1.0 - alpha / A) / a0);
}

static float refRunBiquad(float x, float b0, float b1, float b2,
                          float a1, float a2, float *z1, float *z2)
{
	const float y = b0 * x + *z1;
	*z1 = b1 * x - a1 * y + *z2;
	*z2 = b2 * x - a2 * y;
	return y;
}

static void refProcess(JamesDSPLib *jdsp, size_t n)
{
	DynamicEq *d = &jdsp->dynamicEq;
	if (!d->numBands || d->mix <= 0.0f)
		return;

	float *left = jdsp->tmpBuffer[0];
	float *right = jdsp->tmpBuffer[1];
	const float fs = d->fs > 0.0f ? d->fs : 48000.0f;

	for (size_t i = 0; i < n; i++)
	{
		const float dryL = left[i], dryR = right[i];
		float l, r, mono;

		if (d->msMode == MS_MODE_STEREO)
		{
			l = dryL; r = dryR;
			mono = (dryL + dryR) * 0.5f;
		}
		else
		{
			const float mid = (dryL + dryR) * 0.5f;
			const float side = (dryL - dryR) * 0.5f;
			if (d->msMode == MS_MODE_MID) { l = mid; r = side; }
			else                          { l = side; r = mid; }
			mono = l;
		}

		for (int k = 0; k < d->numBands; k++)
		{
			DynEqBand *b = &d->band[k];
			if (b->rangeDb == 0.0f)
				continue;

			const float sc = refRunBiquad(mono, b->sb0, b->sb1, b->sb2,
			                              b->sa1, b->sa2, &b->sz1[0], &b->sz2[0]);
			const float mag = fabsf(sc);
			const float c = mag > b->env ? b->attC : b->relC;
			b->env = mag + c * (b->env - mag);

			const float envDb = 20.0f * log10f(b->env > 1e-6f ? b->env : 1e-6f);
			float target = 0.0f;
			const float over = envDb - b->thresholdDb;
			if (b->mode == DYNEQ_MODE_COMPRESS)
			{
				if (over > 0.0f)
					target = -over * (1.0f - 1.0f / b->ratio);
			}
			else
			{
				if (over < 0.0f)
					target = -over * (1.0f - 1.0f / b->ratio);
			}
			if (b->rangeDb < 0.0f)
			{
				if (target < b->rangeDb) target = b->rangeDb;
				if (target > 0.0f) target = 0.0f;
			}
			else
			{
				if (target > b->rangeDb) target = b->rangeDb;
				if (target < 0.0f) target = 0.0f;
			}
			b->gainDb = target;

			l = refRunBiquad(l, b->b0, b->b1, b->b2, b->a1, b->a2,
			                 &b->z1[0], &b->z2[0]);
			if (d->msMode == MS_MODE_STEREO)
				r = refRunBiquad(r, b->b0, b->b1, b->b2, b->a1, b->a2,
				                 &b->z1[1], &b->z2[1]);
		}

		if (++d->redesign >= DYNEQ_REDESIGN)
		{
			d->redesign = 0;
			for (int k = 0; k < d->numBands; k++)
			{
				DynEqBand *b = &d->band[k];
				if (fabsf(b->gainDb - b->appliedDb) > DYNEQ_EPS_DB)
				{
					b->appliedDb = b->gainDb;
					refDesignPeaking(b, fs, b->appliedDb);
				}
			}
		}

		float wetL, wetR;
		if (d->msMode == MS_MODE_STEREO)
		{
			wetL = l; wetR = r;
		}
		else
		{
			const float mid = (d->msMode == MS_MODE_MID) ? l : r;
			const float side = (d->msMode == MS_MODE_MID) ? r : l;
			wetL = mid + side;
			wetR = mid - side;
		}

		if (d->mix >= 1.0f)
		{
			left[i] = wetL;
			right[i] = wetR;
		}
		else
		{
			left[i] = dryL + (wetL - dryL) * d->mix;
			right[i] = dryR + (wetR - dryR) * d->mix;
		}
	}
}

/* ---- the harness ---------------------------------------------------------- */

static JamesDSPLib gRef, gNew;
static float refL[MAXN], refR[MAXN], newL[MAXN], newR[MAXN];
static float srcL[MAXN], srcR[MAXN];
static unsigned rng = 12345u;
static int failures = 0;
static long samplesRun = 0;

static unsigned nextRand(void)
{
	rng = rng * 1664525u + 1013904223u;
	return rng >> 8;
}
static float uni(void) { return (float)(nextRand() & 0xFFFF) / 32768.0f - 1.0f; }

typedef struct
{
	const char *name;
	int bands;
	float vals[4][DYNEQ_VALUES_PER_BAND];
	float mix;
	int ms;
	float fs;
} Setup;

/* freq, q, threshold, ratio, attack, release, range, mode */
static const Setup kSetups[] =
{
	{ "one compress band", 1, { { 3000, 2, -20, 4, 5, 100, -12, 0 } }, 100, MS_MODE_STEREO, 48000 },
	{ "four mixed bands", 4, { { 120, 1, -30, 3, 2, 80, -9, 0 }, { 900, 3, -35, 2, 10, 200, 6, 1 },
	                           { 3500, 4, -25, 8, 1, 50, -18, 0 }, { 9000, 0.7f, -50, 5, 20, 400, 12, 1 } },
	  100, MS_MODE_STEREO, 48000 },
	{ "mid mode, partial mix", 3, { { 200, 1, -28, 6, 3, 90, -15, 0 }, { 2500, 2, -40, 4, 8, 150, 9, 1 },
	                                { 7000, 5, -22, 10, 0.5f, 30, -24, 0 } }, 60, MS_MODE_MID, 44100 },
	{ "side mode", 2, { { 500, 2, -45, 3, 4, 120, 10, 1 }, { 5000, 1.5f, -30, 12, 6, 60, -8, 0 } },
	  100, MS_MODE_SIDE, 96000 },
	{ "idle band among live ones", 3, { { 300, 1, -30, 4, 5, 100, 0, 0 }, { 1500, 2, -30, 4, 5, 100, -12, 0 },
	                                    { 6000, 2, -30, 4, 5, 100, 12, 1 } }, 100, MS_MODE_STEREO, 48000 },
	{ "extreme ratio and range", 4, { { 20, 8, 0, 20, 0.5f, 5, -24, 0 }, { 20000, 0.3f, -60, 1, 200, 2000, 24, 1 },
	                                  { 1000, 8, -60, 20, 0.5f, 5, 24, 1 }, { 60, 0.3f, 0, 20, 200, 2000, -24, 0 } },
	  100, MS_MODE_STEREO, 192000 },
};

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
			/* Quiet bed with loud bursts, so the follower goes both ways. */
			const float env = ((t / 6000) % 3 == 1) ? 0.7f : 0.04f;
			a = env * uni();
			b = env * (0.6f * uni() + 0.4f * a / (env > 0 ? env : 1.0f));
			break;
		}
		case SIG_SINE:
			a = 0.5f * (float)sin(2.0 * M_PI * 440.0 * (double)t / 48000.0) +
			    0.3f * (float)sin(2.0 * M_PI * 3100.0 * (double)t / 48000.0);
			b = 0.4f * (float)sin(2.0 * M_PI * 1500.0 * (double)t / 48000.0);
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

static void prepareLib(JamesDSPLib *j, const Setup *s, float *l, float *r)
{
	memset(j, 0, sizeof(*j));
	j->fs = s->fs;
	j->tmpBuffer[0] = l;
	j->tmpBuffer[1] = r;
	DynamicEqSetBands(j, &s->vals[0][0], s->bands);
	DynamicEqSetParam(j, s->mix, s->ms);
	DynamicEqEnable(j);
}

/* Everything the effect keeps, gainDb included: it carries from one call to
   the next, and a band that is switched off and back on designs its filter
   from it. */
static int sameState(const DynamicEq *a, const DynamicEq *b)
{
	if (a->numBands != b->numBands || a->redesign != b->redesign || a->fs != b->fs)
		return 0;
	for (int k = 0; k < a->numBands; k++)
		if (memcmp(&a->band[k], &b->band[k], sizeof(DynEqBand)) != 0)
			return 0;
	return 1;
}

static void runSetup(const Setup *s, int sig)
{
	prepareLib(&gRef, s, refL, refR);
	prepareLib(&gNew, s, newL, newR);
	long pos = 0, total = 0;
	int ok = 1, blocks = 0;
	/* Block sizes that do not line up with the 32 sample interval, so the
	   counter carries over from one call to the next. */
	static const int sizes[] = { 1, 7, 31, 32, 33, 64, 100, 257, 1024, 4000, 5, 2 };
	while (total < 300000 && ok)
	{
		const int n = sizes[blocks % (int)(sizeof(sizes) / sizeof(sizes[0]))];
		makeBlock(sig, pos, n);
		memcpy(refL, srcL, n * sizeof(float)); memcpy(refR, srcR, n * sizeof(float));
		memcpy(newL, srcL, n * sizeof(float)); memcpy(newR, srcR, n * sizeof(float));
		refProcess(&gRef, (size_t)n);
		DynamicEqProcess(&gNew, (size_t)n);
		if (memcmp(refL, newL, n * sizeof(float)) || memcmp(refR, newR, n * sizeof(float)))
			ok = 0;
		else if (!sameState(&gRef.dynamicEq, &gNew.dynamicEq))
			ok = 0;
		pos += n; total += n; blocks++;
	}
	samplesRun += total;
	printf("  %-26s %-20s %s\n", s->name, kSigName[sig], ok ? "identical" : "DIFFERENT");
	if (!ok) failures++;
}

/* Bands that are switched off (range 0) and on again between blocks whose
   length does not line up with the redesign interval. The settings change
   goes to both copies. After every block the output and all state must match,
   and since the off band keeps whatever gainDb it had, the filter it gets
   when it comes back depends on that value being the old one exactly. */
static void runToggle(int sig)
{
	static const int sizes[] = { 240, 441, 100, 37, 1000, 33, 239, 480 };
	const Setup *s = &kSetups[1];
	float vals[4][DYNEQ_VALUES_PER_BAND];
	memcpy(vals, s->vals, sizeof(vals));
	prepareLib(&gRef, s, refL, refR);
	prepareLib(&gNew, s, newL, newR);
	long pos = 0, total = 0;
	int blocks = 0, outBad = 0, stateBad = 0;
	while (total < 300000 && !outBad)
	{
		const int n = sizes[blocks % (int)(sizeof(sizes) / sizeof(sizes[0]))];
		/* Band 1 is off for two blocks in five, band 2 for one in three. */
		const int off1 = (blocks % 5 == 1 || blocks % 5 == 2);
		const int off2 = (blocks % 3 == 0);
		vals[1][6] = off1 ? 0.0f : s->vals[1][6];
		vals[2][6] = off2 ? 0.0f : s->vals[2][6];
		DynamicEqSetBands(&gRef, &vals[0][0], s->bands);
		DynamicEqSetBands(&gNew, &vals[0][0], s->bands);
		makeBlock(sig, pos, n);
		memcpy(refL, srcL, n * sizeof(float)); memcpy(refR, srcR, n * sizeof(float));
		memcpy(newL, srcL, n * sizeof(float)); memcpy(newR, srcR, n * sizeof(float));
		refProcess(&gRef, (size_t)n);
		DynamicEqProcess(&gNew, (size_t)n);
		if (memcmp(refL, newL, n * sizeof(float)) || memcmp(refR, newR, n * sizeof(float)))
			outBad = 1;
		else if (!sameState(&gRef.dynamicEq, &gNew.dynamicEq))
			stateBad = 1;
		pos += n; total += n; blocks++;
	}
	samplesRun += total;
	printf("  %-26s %-20s %s\n", "bands switched off and on", kSigName[sig],
	       outBad ? "DIFFERENT (output)" : stateBad ? "DIFFERENT (state only)" : "identical");
	if (outBad || stateBad) failures++;
}

static double nowNs(void)
{
	struct timespec ts;
	clock_gettime(CLOCK_MONOTONIC, &ts);
	return (double)ts.tv_sec * 1e9 + (double)ts.tv_nsec;
}

static void timing(void)
{
	const Setup *s = &kSetups[1];
	const int n = 1024, loops = 4000;
	double bestRef = 1e30, bestNew = 1e30;
	for (int rep = 0; rep < 5; rep++)
	{
		prepareLib(&gRef, s, refL, refR);
		prepareLib(&gNew, s, newL, newR);
		makeBlock(SIG_MUSIC, 0, n);
		double t0 = nowNs();
		for (int i = 0; i < loops; i++)
		{
			memcpy(refL, srcL, n * sizeof(float)); memcpy(refR, srcR, n * sizeof(float));
			refProcess(&gRef, (size_t)n);
		}
		double t1 = nowNs();
		for (int i = 0; i < loops; i++)
		{
			memcpy(newL, srcL, n * sizeof(float)); memcpy(newR, srcR, n * sizeof(float));
			DynamicEqProcess(&gNew, (size_t)n);
		}
		double t2 = nowNs();
		if (t1 - t0 < bestRef) bestRef = t1 - t0;
		if (t2 - t1 < bestNew) bestNew = t2 - t1;
	}
	const double per = (double)n * loops;
	printf("\ncost, four bands, per sample: before %.1f ns, now %.1f ns (%.2fx)\n",
	       bestRef / per, bestNew / per, bestRef / bestNew);
}

int main(void)
{
	printf("== dynamic EQ: before and after, byte for byte ==\n");
	for (size_t i = 0; i < sizeof(kSetups) / sizeof(kSetups[0]); i++)
		for (int sig = 0; sig < SIG_COUNT; sig++)
			runSetup(&kSetups[i], sig);
	for (int sig = 0; sig < SIG_COUNT; sig++)
		runToggle(sig);
	printf("\n%ld samples per channel compared in total\n", samplesRun);
	timing();
	printf("%s\n", failures ? "FAIL" : "PASS");
	return failures ? 1 : 0;
}
