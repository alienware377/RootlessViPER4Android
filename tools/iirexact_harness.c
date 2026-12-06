// Do the IIR equaliser and the DDC still produce the very same bytes?
//
// Both used to run every section for one sample before moving to the next
// sample, reloading and storing each section's state around every sample. They
// now run each section over the whole block (the DDC in chunks, because the
// value passed between its sections is a double). The arithmetic of a section
// is unchanged, so the output must be too. This runs the previous loops
// (copied below, untouched) and the engine's own side by side and compares
// every output sample and all filter state bit for bit.
//
//   NDK=$LOCALAPPDATA/Android/Sdk/ndk/<ver>/toolchains/llvm/prebuilt/windows-x86_64/bin
//   J=app/src/main/cpp/libjamesdsp/Main/libjamesdsp/jni/jamesdsp/jdsp
//   $NDK/aarch64-linux-android29-clang -O2 -w -ffp-contract=on -I $J \
//       tools/iirexact_harness.c $J/Effects/multimodalEQ.c $J/Effects/vdc.c \
//       tools/lockstub.c -Wl,--unresolved-symbols=ignore-all -lm -o iirexact
//
// Only the IIR and DDC paths run; the FIR parts of multimodalEQ.c are never
// called, which is why unresolved symbols are allowed at link time.
// -ffp-contract=on is what the app is built with (clang's default), so a fused
// multiply-add lands where it does in the shipped library. Run it at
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

#define MAXN 4096

/* ---- the loops as they were before the change --------------------------- */

static void refEqProcess(JamesDSPLib *jdsp, size_t n)
{
	for (size_t smp = 0; smp < n; smp++)
	{
		float x1 = jdsp->tmpBuffer[0][smp];
		float x2 = jdsp->tmpBuffer[1][smp];
		for (int i = 0; i < NUMPTS - 1; i++)
		{
			for (char j = 0; j < jdsp->mEQ.sec[i]; j++)
			{
				float y1 = x1 - jdsp->mEQ.z1_AL[i * jdsp->mEQ.nSec + j] - jdsp->mEQ.z2_AL[i * jdsp->mEQ.nSec + j];
				x1 = jdsp->mEQ.d0[i * jdsp->mEQ.nSec + j] * y1 + jdsp->mEQ.d1[i * jdsp->mEQ.nSec + j] * jdsp->mEQ.z1_AL[i * jdsp->mEQ.nSec + j] + jdsp->mEQ.z2_AL[i * jdsp->mEQ.nSec + j];
				jdsp->mEQ.z2_AL[i * jdsp->mEQ.nSec + j] = jdsp->mEQ.z2_AL[i * jdsp->mEQ.nSec + j] + jdsp->mEQ.c2[i * jdsp->mEQ.nSec + j] * jdsp->mEQ.z1_AL[i * jdsp->mEQ.nSec + j];
				jdsp->mEQ.z1_AL[i * jdsp->mEQ.nSec + j] = jdsp->mEQ.z1_AL[i * jdsp->mEQ.nSec + j] + jdsp->mEQ.c1[i * jdsp->mEQ.nSec + j] * y1;
				float y2 = x2 - jdsp->mEQ.z1_AR[i * jdsp->mEQ.nSec + j] - jdsp->mEQ.z2_AR[i * jdsp->mEQ.nSec + j];
				x2 = jdsp->mEQ.d0[i * jdsp->mEQ.nSec + j] * y2 + jdsp->mEQ.d1[i * jdsp->mEQ.nSec + j] * jdsp->mEQ.z1_AR[i * jdsp->mEQ.nSec + j] + jdsp->mEQ.z2_AR[i * jdsp->mEQ.nSec + j];
				jdsp->mEQ.z2_AR[i * jdsp->mEQ.nSec + j] = jdsp->mEQ.z2_AR[i * jdsp->mEQ.nSec + j] + jdsp->mEQ.c2[i * jdsp->mEQ.nSec + j] * jdsp->mEQ.z1_AR[i * jdsp->mEQ.nSec + j];
				jdsp->mEQ.z1_AR[i * jdsp->mEQ.nSec + j] = jdsp->mEQ.z1_AR[i * jdsp->mEQ.nSec + j] + jdsp->mEQ.c1[i * jdsp->mEQ.nSec + j] * y2;
			}
		}
		jdsp->tmpBuffer[0][smp] = x1 * jdsp->mEQ.overallGain;
		jdsp->tmpBuffer[1][smp] = x2 * jdsp->mEQ.overallGain;
	}
}

static void refSOS(DirectForm2 *df2, double x1, double x2, double *Out_y1, double *Out_y2)
{
	double w1 = x1 - df2->a1*df2->v1L - df2->a2*df2->v2L;
	double y1 = df2->b0*w1 + df2->b1*df2->v1L + df2->b2*df2->v2L;
	df2->v2L = df2->v1L;
	df2->v1L = w1;
	*Out_y1 = y1;
	double w2 = x2 - df2->a1*df2->v1R - df2->a2*df2->v2R;
	double y2 = df2->b0*w2 + df2->b1*df2->v1R + df2->b2*df2->v2R;
	df2->v2R = df2->v1R;
	df2->v1R = w2;
	*Out_y2 = y2;
}

static void refDdcProcess(JamesDSPLib *jdsp, size_t n)
{
	if (jdsp->vdcFl.usedSOSCount)
	{
		for (size_t i = 0; i < n; i++)
		{
			double sampleOutL = (double)jdsp->tmpBuffer[0][i], sampleOutR = (double)jdsp->tmpBuffer[1][i];
			for (int j = 0; j < jdsp->vdcFl.usedSOSCount; j++)
				refSOS(&jdsp->vdcFl.sosPointer[j], sampleOutL, sampleOutR, &sampleOutL, &sampleOutR);
			jdsp->tmpBuffer[0][i] = (float)sampleOutL;
			jdsp->tmpBuffer[1][i] = (float)sampleOutR;
		}
	}
}

/* ---- the harness ---------------------------------------------------------- */

static JamesDSPLib *gRef, *gNew;
static float refL[MAXN], refR[MAXN], newL[MAXN], newR[MAXN];
static float srcL[MAXN], srcR[MAXN];
static unsigned rng = 777u;
static int failures = 0;
static long samplesRun = 0;

static unsigned nextRand(void)
{
	rng = rng * 1664525u + 1013904223u;
	return rng >> 8;
}
static float uni(void) { return (float)(nextRand() & 0xFFFF) / 32768.0f - 1.0f; }

enum { SIG_MUSIC, SIG_SINE, SIG_BURST_SILENCE, SIG_FULLSCALE, SIG_TINY, SIG_IMPULSES, SIG_COUNT };
static const char *kSigName[] = { "music-like noise", "sines", "loud then silence", "full scale", "tiny and denormal", "impulses" };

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
			a = 0.5f * (float)sin(2.0 * M_PI * 90.0 * (double)t / 48000.0) +
			    0.3f * (float)sin(2.0 * M_PI * 3100.0 * (double)t / 48000.0);
			b = 0.4f * (float)sin(2.0 * M_PI * 11000.0 * (double)t / 48000.0);
			break;
		case SIG_BURST_SILENCE:
			a = (t % 40000) < 12000 ? 0.9f * uni() : 0.0f;
			b = (t % 40000) < 12000 ? 0.9f * uni() : 0.0f;
			break;
		case SIG_FULLSCALE:
			a = (t & 1) ? 1.0f : -1.0f;
			b = uni() > 0.0f ? 1.0f : -1.0f;
			break;
		case SIG_IMPULSES:
			a = (t % 1500) == 0 ? 1.0f : 0.0f;
			b = (t % 2203) == 0 ? -1.0f : 0.0f;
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

/* Block sizes that straddle the DDC chunk (256) and are not multiples of
   anything else. */
static const int kSizes[] = { 1, 7, 255, 256, 257, 33, 512, 1000, 4096, 100, 2, 3000 };
#define NSIZES ((int)(sizeof(kSizes) / sizeof(kSizes[0])))

/* ---- equaliser ------------------------------------------------------------ */

/* The coefficient design is what MultimodalEqualizerAxisInterpolation does for
   its IIR modes, with the 15 control points given directly. */
static void designEq(JamesDSPLib *j, int order, const double *freq, const double *gains)
{
	memset(j, 0, sizeof(*j));
	j->fs = 48000.0f;
	j->mEQ.order = order;
	j->mEQ.nSec = order >> 1;
	j->mEQ.operatingMode = 1;
	for (int i = 0; i < NUMPTS - 1; i++)
	{
		double dB = gains[i + 1] - gains[i];
		double designFreq = i ? (freq[i + 1] + freq[i]) * 0.5 : freq[i];
		double overallGain = i == 0 ? gains[i] : 0.0;
		float dummy;
		j->mEQ.sec[i] = HSHOSVF(j->fs, designFreq, j->mEQ.order, dB, overallGain,
		                        j->mEQ.c1 + i * j->mEQ.nSec, j->mEQ.c2 + i * j->mEQ.nSec,
		                        j->mEQ.d0 + i * j->mEQ.nSec, j->mEQ.d1 + i * j->mEQ.nSec,
		                        i == 0 ? &j->mEQ.overallGain : &dummy);
	}
}

static void makeCurve(int kind, double *freq, double *gains)
{
	for (int i = 0; i < NUMPTS; i++)
	{
		freq[i] = 25.0 * pow(18000.0 / 25.0, (double)i / (NUMPTS - 1));
		switch (kind)
		{
		case 0: gains[i] = 12.0 * (double)uni(); break;                 /* every band moves */
		case 1: gains[i] = (i % 3 == 0) ? 0.0 : 9.0 * (double)uni(); break; /* some bands idle */
		case 2: gains[i] = (i & 1) ? 15.0 : -15.0; break;                 /* wide swings */
		case 3: gains[i] = 3.0; break;                                    /* flat: no sections at all, gain only */
		default: gains[i] = i < 7 ? 10.0 : -10.0; break;
		}
	}
}

static int eqStateSame(const JamesDSPLib *a, const JamesDSPLib *b)
{
	return !memcmp(&a->mEQ.z1_AL, &b->mEQ.z1_AL, sizeof(a->mEQ.z1_AL)) &&
	       !memcmp(&a->mEQ.z2_AL, &b->mEQ.z2_AL, sizeof(a->mEQ.z2_AL)) &&
	       !memcmp(&a->mEQ.z1_AR, &b->mEQ.z1_AR, sizeof(a->mEQ.z1_AR)) &&
	       !memcmp(&a->mEQ.z2_AR, &b->mEQ.z2_AR, sizeof(a->mEQ.z2_AR));
}

static void runEq(int order, int curve, int sig)
{
	double freq[NUMPTS], gains[NUMPTS];
	makeCurve(curve, freq, gains);
	designEq(gRef, order, freq, gains);
	designEq(gNew, order, freq, gains);
	gRef->tmpBuffer[0] = refL; gRef->tmpBuffer[1] = refR;
	gNew->tmpBuffer[0] = newL; gNew->tmpBuffer[1] = newR;
	long pos = 0, total = 0;
	int ok = 1, blocks = 0;
	while (total < 120000 && ok)
	{
		const int n = kSizes[blocks % NSIZES];
		makeBlock(sig, pos, n);
		memcpy(refL, srcL, n * sizeof(float)); memcpy(refR, srcR, n * sizeof(float));
		memcpy(newL, srcL, n * sizeof(float)); memcpy(newR, srcR, n * sizeof(float));
		refEqProcess(gRef, (size_t)n);
		MultimodalEqualizerProcess(gNew, (size_t)n);
		if (memcmp(refL, newL, n * sizeof(float)) || memcmp(refR, newR, n * sizeof(float)) ||
		    !eqStateSame(gRef, gNew))
			ok = 0;
		pos += n; total += n; blocks++;
	}
	samplesRun += total;
	if (!ok)
	{
		printf("  EQ order %2d curve %d %-20s DIFFERENT\n", order, curve, kSigName[sig]);
		failures++;
	}
}

/* ---- DDC ------------------------------------------------------------------ */

static void makeSos(JamesDSPLib *j, int count, unsigned seed)
{
	unsigned s = seed;
	memset(&j->vdcFl, 0, sizeof(j->vdcFl));
	j->vdcFl.sosPointer = (DirectForm2 *)calloc((size_t)count, sizeof(DirectForm2));
	j->vdcFl.usedSOSCount = count;
	for (int k = 0; k < count; k++)
	{
		s = s * 1664525u + 1013904223u;
		const double f0 = 40.0 * pow(400.0, (double)((s >> 8) & 0xFFFF) / 65535.0);
		s = s * 1664525u + 1013904223u;
		const double q = 0.5 + 6.0 * (double)((s >> 8) & 0xFFFF) / 65535.0;
		s = s * 1664525u + 1013904223u;
		const double gdb = -14.0 + 28.0 * (double)((s >> 8) & 0xFFFF) / 65535.0;
		/* RBJ peaking section, stable for any of these values. */
		const double A = pow(10.0, gdb / 40.0);
		const double w0 = 2.0 * M_PI * f0 / 48000.0;
		const double alpha = sin(w0) / (2.0 * q);
		const double a0 = 1.0 + alpha / A;
		DirectForm2 *d = &j->vdcFl.sosPointer[k];
		d->b0 = (1.0 + alpha * A) / a0;
		d->b1 = (-2.0 * cos(w0)) / a0;
		d->b2 = (1.0 - alpha * A) / a0;
		d->a1 = (-2.0 * cos(w0)) / a0;
		d->a2 = (1.0 - alpha / A) / a0;
	}
}

static void runDdc(int count, int sig)
{
	makeSos(gRef, count, 99u + (unsigned)count);
	makeSos(gNew, count, 99u + (unsigned)count);
	gRef->tmpBuffer[0] = refL; gRef->tmpBuffer[1] = refR;
	gNew->tmpBuffer[0] = newL; gNew->tmpBuffer[1] = newR;
	long pos = 0, total = 0;
	int ok = 1, blocks = 0;
	while (total < 120000 && ok)
	{
		const int n = kSizes[blocks % NSIZES];
		makeBlock(sig, pos, n);
		memcpy(refL, srcL, n * sizeof(float)); memcpy(refR, srcR, n * sizeof(float));
		memcpy(newL, srcL, n * sizeof(float)); memcpy(newR, srcR, n * sizeof(float));
		refDdcProcess(gRef, (size_t)n);
		DDCProcess(gNew, (size_t)n);
		if (memcmp(refL, newL, n * sizeof(float)) || memcmp(refR, newR, n * sizeof(float)) ||
		    memcmp(gRef->vdcFl.sosPointer, gNew->vdcFl.sosPointer, (size_t)count * sizeof(DirectForm2)))
			ok = 0;
		pos += n; total += n; blocks++;
	}
	samplesRun += total;
	if (!ok)
	{
		printf("  DDC %2d sections %-20s DIFFERENT\n", count, kSigName[sig]);
		failures++;
	}
	free(gRef->vdcFl.sosPointer); gRef->vdcFl.sosPointer = 0;
	free(gNew->vdcFl.sosPointer); gNew->vdcFl.sosPointer = 0;
}

/* ---- cost ------------------------------------------------------------------ */

static double nowNs(void)
{
	struct timespec ts;
	clock_gettime(CLOCK_MONOTONIC, &ts);
	return (double)ts.tv_sec * 1e9 + (double)ts.tv_nsec;
}

static void timeEq(int order)
{
	double freq[NUMPTS], gains[NUMPTS];
	makeCurve(0, freq, gains);
	const int n = 1024, loops = 1500;
	double bestRef = 1e30, bestNew = 1e30;
	for (int rep = 0; rep < 5; rep++)
	{
		designEq(gRef, order, freq, gains);
		designEq(gNew, order, freq, gains);
		gRef->tmpBuffer[0] = refL; gRef->tmpBuffer[1] = refR;
		gNew->tmpBuffer[0] = newL; gNew->tmpBuffer[1] = newR;
		makeBlock(SIG_MUSIC, 0, n);
		double t0 = nowNs();
		for (int i = 0; i < loops; i++)
		{
			memcpy(refL, srcL, n * sizeof(float)); memcpy(refR, srcR, n * sizeof(float));
			refEqProcess(gRef, (size_t)n);
		}
		double t1 = nowNs();
		for (int i = 0; i < loops; i++)
		{
			memcpy(newL, srcL, n * sizeof(float)); memcpy(newR, srcR, n * sizeof(float));
			MultimodalEqualizerProcess(gNew, (size_t)n);
		}
		double t2 = nowNs();
		if (t1 - t0 < bestRef) bestRef = t1 - t0;
		if (t2 - t1 < bestNew) bestNew = t2 - t1;
	}
	const double per = (double)n * loops;
	printf("cost, IIR EQ order %2d, 14 bands, per sample: before %.1f ns, now %.1f ns (%.2fx)\n",
	       order, bestRef / per, bestNew / per, bestRef / bestNew);
}

static void timeDdc(int count)
{
	const int n = 1024, loops = 1500;
	double bestRef = 1e30, bestNew = 1e30;
	for (int rep = 0; rep < 5; rep++)
	{
		makeSos(gRef, count, 5u);
		makeSos(gNew, count, 5u);
		gRef->tmpBuffer[0] = refL; gRef->tmpBuffer[1] = refR;
		gNew->tmpBuffer[0] = newL; gNew->tmpBuffer[1] = newR;
		makeBlock(SIG_MUSIC, 0, n);
		double t0 = nowNs();
		for (int i = 0; i < loops; i++)
		{
			memcpy(refL, srcL, n * sizeof(float)); memcpy(refR, srcR, n * sizeof(float));
			refDdcProcess(gRef, (size_t)n);
		}
		double t1 = nowNs();
		for (int i = 0; i < loops; i++)
		{
			memcpy(newL, srcL, n * sizeof(float)); memcpy(newR, srcR, n * sizeof(float));
			DDCProcess(gNew, (size_t)n);
		}
		double t2 = nowNs();
		if (t1 - t0 < bestRef) bestRef = t1 - t0;
		if (t2 - t1 < bestNew) bestNew = t2 - t1;
		free(gRef->vdcFl.sosPointer); gRef->vdcFl.sosPointer = 0;
		free(gNew->vdcFl.sosPointer); gNew->vdcFl.sosPointer = 0;
	}
	const double per = (double)n * loops;
	printf("cost, DDC %2d sections, per sample: before %.1f ns, now %.1f ns (%.2fx)\n",
	       count, bestRef / per, bestNew / per, bestRef / bestNew);
}

int main(void)
{
	gRef = (JamesDSPLib *)calloc(1, sizeof(JamesDSPLib));
	gNew = (JamesDSPLib *)calloc(1, sizeof(JamesDSPLib));
	printf("== IIR equaliser and DDC: before and after, byte for byte ==\n");
	for (int order = 4; order <= 12; order += 2)
		for (int curve = 0; curve < 5; curve++)
			for (int sig = 0; sig < SIG_COUNT; sig++)
				runEq(order, curve, sig);
	static const int counts[] = { 1, 2, 5, 13, 32 };
	for (size_t c = 0; c < sizeof(counts) / sizeof(counts[0]); c++)
		for (int sig = 0; sig < SIG_COUNT; sig++)
			runDdc(counts[c], sig);
	printf("%ld samples per channel compared in total\n\n", samplesRun);
	timeEq(4);
	timeEq(12);
	timeDdc(6);
	timeDdc(24);
	printf("%s\n", failures ? "FAIL" : "PASS");
	return failures ? 1 : 0;
}
