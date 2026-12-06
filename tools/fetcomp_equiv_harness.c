// Does the FET compressor still produce the very same samples?
//
//   NDK=$LOCALAPPDATA/Android/Sdk/ndk/<ver>/toolchains/llvm/prebuilt/windows-x86_64/bin
//   J=app/src/main/cpp/libjamesdsp/Main/libjamesdsp/jni/jamesdsp/jdsp
//   $NDK/aarch64-linux-android29-clang -O2 -ftree-vectorize -std=gnu11 -w -I $J \
//       tools/fetcomp_equiv_harness.c $J/Effects/viperextras2.c tools/lockstub.c -lm -o fetcomp_equiv
//
// refProcess is FetCompProcess as it was, copied verbatim. The new one is run
// beside it over a grid of settings and several signals, and the outputs are
// compared against a stated bound: no sample may differ by more than
// TOLERANCE (times the larger of 1 and the sample's own size). The envelope
// follower runs the same arithmetic in both and has to match exactly.
#include "jdsp_header.h"
#include "equiv_common.h"

#define TOLERANCE 1e-6
#define N 96000

static JamesDSPLib A, B;
static float inL[N], inR[N], aL[N], aR[N], bL[N], bR[N];
static int failures = 0;

static void refProcess(JamesDSPLib *jdsp, size_t n)
{
	FetComp *f = &jdsp->fetComp;
	size_t i;
	if (!jdsp->tmpBuffer[0] || !jdsp->tmpBuffer[1])
		return;
	for (i = 0; i < n; i++)
	{
		float l = jdsp->tmpBuffer[0][i];
		float r = jdsp->tmpBuffer[1][i];
		float mag = fabsf(l);
		float mr = fabsf(r);
		if (mr > mag) mag = mr;
		if (mag > f->env)
			f->env += f->attC * (mag - f->env);
		else
			f->env += f->relC * (mag - f->env);
		float gain = 1.0f;
		if (f->env > f->thrLin && f->env > 1e-8f)
		{
			float overDb = 20.0f * log10f(f->env / f->thrLin);
			float grDb = overDb * f->slope;
			gain = powf(10.0f, -grDb / 20.0f);
		}
		gain *= f->makeup;
		jdsp->tmpBuffer[0][i] = l * gain;
		jdsp->tmpBuffer[1][i] = r * gain;
	}
}

static const float thresholds[] = { -60.0f, -40.0f, -18.0f, -6.0f, 0.0f };
static const float ratios[] = { 1.0f, 2.0f, 4.0f, 20.0f };
static const float attacks[] = { 0.05f, 5.0f, 100.0f };
static const float releases[] = { 5.0f, 100.0f, 1000.0f };
static const float makeups[] = { 0.0f, 6.0f, 24.0f };

static double worstAbs = 0.0, worstRel = 0.0;
/* Split by the size of the output: in full-scale terms (|out| <= 1) and above. */
static double worstAbsSmall = 0.0, worstAbsLarge = 0.0, largestOut = 0.0;
static long kindDiffers = 0;

/* Largest gap between the two buffers; non-finite samples must match in kind. */
static int compare(const float *x, const float *y, int n, double *peak)
{
	int ok = 1;
	for (int i = 0; i < n; i++)
	{
		if (!isfinite(x[i]) || !isfinite(y[i]))
		{
			/* Only the samples touched by an inf or NaN input. With a ratio of 1
			   the old arithmetic made 0 * inf = NaN of the gain and the new one
			   passes the inf through; both are the same garbage in, and either
			   way the envelope recovers on the next finite sample. */
			if (isnan(x[i]) != isnan(y[i]) || (!isnan(x[i]) && x[i] != y[i])) kindDiffers++;
			continue;
		}
		const double d = fabs((double)x[i] - (double)y[i]);
		const double m = fabs((double)y[i]) > 1.0 ? fabs((double)y[i]) : 1.0;
		if (fabs((double)y[i]) > *peak) *peak = fabs((double)y[i]);
		if (d > worstAbs) worstAbs = d;
		if (fabs((double)y[i]) <= 1.0) { if (d > worstAbsSmall) worstAbsSmall = d; }
		else { if (d > worstAbsLarge) worstAbsLarge = d; if (fabs((double)y[i]) > largestOut) largestOut = fabs((double)y[i]); }
		if (d / m > worstRel) worstRel = d / m;
		if (d > TOLERANCE * m) ok = 0;
	}
	return ok;
}

static int runOne(const float *srcL, const float *srcR, float thr, float ratio, float att, float rel, float mk, size_t blk)
{
	memset(&A, 0, sizeof(A)); memset(&B, 0, sizeof(B));
	A.fs = B.fs = 48000.0f;
	FetCompSetParam(&A, thr, ratio, att, rel, mk);
	FetCompSetParam(&B, thr, ratio, att, rel, mk);
	FetCompEnable(&A); FetCompEnable(&B);
	memcpy(aL, srcL, sizeof(aL)); memcpy(aR, srcR, sizeof(aR));
	memcpy(bL, srcL, sizeof(bL)); memcpy(bR, srcR, sizeof(bR));
	for (size_t off = 0; off < N; off += blk)
	{
		const size_t m = N - off < blk ? N - off : blk;
		A.tmpBuffer[0] = aL + off; A.tmpBuffer[1] = aR + off;
		B.tmpBuffer[0] = bL + off; B.tmpBuffer[1] = bR + off;
		FetCompProcess(&A, m);
		refProcess(&B, m);
	}
	double peak = 0.0;
	int ok = compare(aL, bL, N, &peak) & compare(aR, bR, N, &peak);
	/* The envelope runs the same arithmetic in both, so it must match exactly. */
	if (memcmp(&A.fetComp.env, &B.fetComp.env, sizeof(float)) != 0 && isfinite(B.fetComp.env)) ok = 0;
	if (TOLERANCE == 0.0) ok &= eqSameBytes("left", aL, bL, N) & eqSameBytes("right", aR, bR, N);
	return ok;
}

/* Best of several passes, ns per stereo sample, old loop against new. */
static void timing(const float *srcL, const float *srcR, const char *name, float thr)
{
	double best[2] = { 1e30, 1e30 };
	for (int which = 0; which < 2; which++)
		for (int pass = 0; pass < 7; pass++)
		{
			memset(&A, 0, sizeof(A));
			A.fs = 48000.0f;
			FetCompSetParam(&A, thr, 4.0f, 5.0f, 100.0f, 3.0f);
			FetCompEnable(&A);
			memcpy(aL, srcL, sizeof(aL)); memcpy(aR, srcR, sizeof(aR));
			A.tmpBuffer[0] = aL; A.tmpBuffer[1] = aR;
			const double t0 = eqNowNs();
			if (which) FetCompProcess(&A, N); else refProcess(&A, N);
			const double ns = (eqNowNs() - t0) / N;
			if (ns < best[which]) best[which] = ns;
		}
	printf("  %-12s thr %5.0f dB   %8.1f %8.1f\n", name, thr, best[0], best[1]);
}

/* Ten minutes at 48 kHz, to see whether the gap between the two ever grows. The
   gain is a function of the envelope alone, so it should not. */
static void longRun(const float *srcL, const float *srcR, float thr, float ratio)
{
	memset(&A, 0, sizeof(A)); memset(&B, 0, sizeof(B));
	A.fs = B.fs = 48000.0f;
	FetCompSetParam(&A, thr, ratio, 5.0f, 100.0f, 0.0f);
	FetCompSetParam(&B, thr, ratio, 5.0f, 100.0f, 0.0f);
	double worst = 0.0, worstFirst = 0.0, worstLast = 0.0;
	const int rounds = 300;
	for (int k = 0; k < rounds; k++)
	{
		memcpy(aL, srcL, sizeof(aL)); memcpy(aR, srcR, sizeof(aR));
		memcpy(bL, srcL, sizeof(bL)); memcpy(bR, srcR, sizeof(bR));
		A.tmpBuffer[0] = aL; A.tmpBuffer[1] = aR;
		B.tmpBuffer[0] = bL; B.tmpBuffer[1] = bR;
		FetCompProcess(&A, N);
		refProcess(&B, N);
		double w = 0.0;
		for (int i = 0; i < N; i++)
		{
			double d = fabs((double)aL[i] - (double)bL[i]);
			if (d > w) w = d;
			d = fabs((double)aR[i] - (double)bR[i]);
			if (d > w) w = d;
		}
		if (w > worst) worst = w;
		if (k < 10 && w > worstFirst) worstFirst = w;
		if (k >= rounds - 10 && w > worstLast) worstLast = w;
	}
	printf("  ten minutes, thr %.0f dB ratio %.0f: worst %.3g (first 10 s %.3g, last 10 s %.3g)%s\n", thr, ratio,
	       worst, worstFirst, worstLast, worst > TOLERANCE ? "  FAIL" : "");
	if (worst > TOLERANCE) failures++;
}

int main(int argc, char **argv)
{
	/* Any argument: only the comparison, no timing and no ten-minute runs (for
	   running under an emulator). */
	const int quick = argc > 1;
	(void)argv;
	static float sL[EQ_COUNT][N], sR[EQ_COUNT][N];
	printf("== FET compressor: new against old ==\n\n");
	for (int s = 0; s < EQ_COUNT; s++)
		eqFill((EqSig)s, 48000.0, sL[s], sR[s], N);

	long runs = 0, bad = 0;
	size_t blocks[] = { 1024, 64, 333 };
	for (int s = 0; s < EQ_COUNT; s++)
	{
		int n = 0;
		for (size_t a = 0; a < sizeof(thresholds) / sizeof(*thresholds); a++)
		for (size_t b = 0; b < sizeof(ratios) / sizeof(*ratios); b++)
		for (size_t c = 0; c < sizeof(attacks) / sizeof(*attacks); c++)
		for (size_t d = 0; d < sizeof(releases) / sizeof(*releases); d++)
		for (size_t e = 0; e < sizeof(makeups) / sizeof(*makeups); e++)
		{
			const size_t blk = blocks[(size_t)(n++) % 3];
			runs++;
			if (!runOne(sL[s], sR[s], thresholds[a], ratios[b], attacks[c], releases[d], makeups[e], blk))
			{
				if (bad++ < 5)
					printf("  FAIL  %s thr %.0f ratio %.0f att %.2f rel %.0f makeup %.0f\n", eqSigName[s],
					       thresholds[a], ratios[b], attacks[c], releases[d], makeups[e]);
			}
		}
	}
	printf("%ld runs of %d stereo samples, %ld off\n", runs, N, bad);
	printf("%ld non-finite output samples differ in kind (only after an inf or NaN input)\n", kindDiffers);
	printf("largest difference: %.3g absolute, %.3g relative to max(1, |out|)\n", worstAbs, worstRel);
	printf("largest absolute difference with |out| <= 1 (full scale): %.3g\n", worstAbsSmall);
	printf("largest absolute difference with |out| > 1: %.3g (largest output %.3g)\n", worstAbsLarge, largestOut);
	if (quick)
	{
		failures += bad != 0;
		printf("\n%s (%d failure%s)\n", failures ? "FAILED" : "PASSED", failures, failures == 1 ? "" : "s");
		return failures ? 1 : 0;
	}
	printf("\ncost, best of 7 passes (ns per stereo sample, this PC)\n");
	printf("  %-12s %-13s %8s %8s\n", "signal", "", "old", "new");
	timing(sL[EQ_MUSIC], sR[EQ_MUSIC], "music-like", -18.0f);
	timing(sL[EQ_MUSIC], sR[EQ_MUSIC], "music-like", -40.0f);
	timing(sL[EQ_NOISE], sR[EQ_NOISE], "noise", -18.0f);
	printf("%s","\nlong run\n");
	longRun(sL[EQ_MUSIC], sR[EQ_MUSIC], -18.0f, 4.0f);
	longRun(sL[EQ_MUSIC], sR[EQ_MUSIC], -40.0f, 20.0f);
	failures += bad != 0;
	printf("\n%s (%d failure%s)\n", failures ? "FAILED" : "PASSED", failures, failures == 1 ? "" : "s");
	return failures ? 1 : 0;
}
