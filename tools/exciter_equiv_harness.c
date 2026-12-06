// Does the exciter still produce the very same samples?
//
//   NDK=$LOCALAPPDATA/Android/Sdk/ndk/<ver>/toolchains/llvm/prebuilt/windows-x86_64/bin
//   J=app/src/main/cpp/libjamesdsp/Main/libjamesdsp/jni/jamesdsp/jdsp
//   $NDK/aarch64-linux-android29-clang -O2 -ftree-vectorize -std=gnu11 -w -I $J \
//       tools/exciter_equiv_harness.c $J/Effects/exciter.c tools/lockstub.c -lm -o exciter_equiv
//
// refShape and refProcess are the shaper and the block loop as they were, with
// the character looked up for every band of every sample. The new loop is run
// beside them for every character, several amounts and drives, and compared
// byte for byte, samples and filter state.
#include "jdsp_header.h"
#include "equiv_common.h"

#define N 96000

static JamesDSPLib A, B;
static float inL[N], inR[N], aL[N], aR[N], bL[N], bR[N];
static int failures = 0;

static float refRun(ExciterStage *s, int ch, float x)
{
	const float y = s->b0 * x + s->z1[ch];
	s->z1[ch] = s->b1 * x - s->a1 * y + s->z2[ch];
	s->z2[ch] = s->b2 * x - s->a2 * y;
	return y;
}

static float refShape(int character, float x)
{
	switch (character)
	{
	case EXCITER_RETRO:
		if (x > 1.0f) return 0.66666667f;
		if (x < -1.0f) return -0.66666667f;
		return x - (x * x * x) * (1.0f / 3.0f);
	case EXCITER_TAPE:
		return x / (1.0f + fabsf(x));
	case EXCITER_TUBE:
		if (x >= 0.0f) return tanhf(x * 1.35f) / 1.35f;
		return tanhf(x * 0.8f) / 0.8f;
	case EXCITER_TRIODE:
		if (x >= 0.0f) return tanhf(x);
		return tanhf(x * 0.55f) / 0.55f;
	case EXCITER_WARM:
	default:
		return tanhf(x);
	}
}

static void refProcess(JamesDSPLib *jdsp, size_t n)
{
	Exciter *e = &jdsp->exciter;
	if (e->mix <= 0.0f || e->transparent)
		return;
	float *left = jdsp->tmpBuffer[0];
	float *right = jdsp->tmpBuffer[1];
	const float drive = e->drive;
	const float inv = 1.0f / drive;
	for (size_t i = 0; i < n; i++)
	{
		const float dry[2] = { left[i], right[i] };
		float wet[2] = { dry[0], dry[1] };
		for (int ch = 0; ch < 2; ch++)
		{
			const float x = dry[ch];
			const float l1 = refRun(&e->split[0], ch, x);
			const float l2 = refRun(&e->split[1], ch, x);
			const float l3 = refRun(&e->split[2], ch, x);
			const float band[EXCITER_BANDS] = { l1, l2 - l1, l3 - l2, x - l3 };
			for (int k = 0; k < EXCITER_BANDS; k++)
			{
				if (e->amount[k] <= 0.0f)
					continue;
				const float shaped = refShape(e->character, band[k] * drive) * inv;
				float delta = (shaped - band[k]) * e->amount[k];
				ExciterDc *dc = &e->dc[k][ch];
				const float out = delta - dc->x1 + e->dcCoef * dc->y1;
				dc->x1 = delta;
				dc->y1 = out;
				delta = out;
				wet[ch] += delta;
			}
		}
		if (e->mix >= 1.0f)
		{
			left[i] = wet[0];
			right[i] = wet[1];
		}
		else
		{
			left[i] = dry[0] + (wet[0] - dry[0]) * e->mix;
			right[i] = dry[1] + (wet[1] - dry[1]) * e->mix;
		}
	}
}

typedef struct { const char *name; float f1, f2, f3, a1, a2, a3, a4, drive, mix; } Setting;
static const Setting settings[] = {
	{ "shipped",       150, 900, 4500, 30, 12, 18, 35,  6, 100 },
	{ "all full",      200, 1000, 6000, 100, 100, 100, 100, 20, 100 },
	{ "one band",      100, 800, 5000,  0, 60,  0,  0, 10, 100 },
	{ "top two",       300, 2000, 8000,  0,  0, 50, 90, 3, 100 },
	{ "partial mix",   150, 900, 4500, 40, 40, 40, 40,  8,  35 },
	{ "tiny drive",    150, 900, 4500, 70, 70, 70, 70,  1, 100 },
};

static void timing(const float *srcL, const float *srcR, const char *name, int character)
{
	double best[2] = { 1e30, 1e30 };
	for (int which = 0; which < 2; which++)
		for (int pass = 0; pass < 7; pass++)
		{
			memset(&A, 0, sizeof(A));
			A.fs = 48000.0f;
			ExciterSetParam(&A, 150, 900, 4500, 30, 12, 18, 35, character, 6.0f, 100.0f);
			ExciterEnable(&A);
			memcpy(aL, srcL, sizeof(aL)); memcpy(aR, srcR, sizeof(aR));
			A.tmpBuffer[0] = aL; A.tmpBuffer[1] = aR;
			const double t0 = eqNowNs();
			if (which) ExciterProcess(&A, N); else refProcess(&A, N);
			const double ns = (eqNowNs() - t0) / N;
			if (ns < best[which]) best[which] = ns;
		}
	printf("  %-10s %8.1f %8.1f\n", name, best[0], best[1]);
}

int main(void)
{
	static float sL[EQ_COUNT][N], sR[EQ_COUNT][N];
	static const char *const charName[EXCITER_CHAR_COUNT] = { "warm", "retro", "tape", "tube", "triode" };
	static const size_t blocks[] = { 1024, 64, 333 };
	long runs = 0, bad = 0;
	printf("== exciter: new loop against the old one, byte for byte ==\n\n");
	for (int s = 0; s < EQ_COUNT; s++)
		eqFill((EqSig)s, 48000.0, sL[s], sR[s], N);
	for (int ch = -1; ch <= EXCITER_CHAR_COUNT; ch++)
	for (int s = 0; s < EQ_COUNT; s++)
	for (size_t st = 0; st < sizeof(settings) / sizeof(settings[0]); st++)
	{
		const Setting *c = &settings[st];
		memset(&A, 0, sizeof(A)); memset(&B, 0, sizeof(B));
		A.fs = B.fs = 48000.0f;
		/* -1 and COUNT are out of range and fall back to warm in SetParam; the
		   struct is then pushed to values SetParam would never write, to see
		   that the unknown-character path still lands on the same shaper. */
		ExciterSetParam(&A, c->f1, c->f2, c->f3, c->a1, c->a2, c->a3, c->a4, ch, c->drive, c->mix);
		ExciterSetParam(&B, c->f1, c->f2, c->f3, c->a1, c->a2, c->a3, c->a4, ch, c->drive, c->mix);
		if (ch < 0) A.exciter.character = B.exciter.character = 77;
		ExciterEnable(&A); ExciterEnable(&B);
		memcpy(aL, sL[s], sizeof(aL)); memcpy(aR, sR[s], sizeof(aR));
		memcpy(bL, sL[s], sizeof(bL)); memcpy(bR, sR[s], sizeof(bR));
		const size_t blk = blocks[(size_t)(s + (int)st + ch + 1) % 3];
		for (size_t off = 0; off < N; off += blk)
		{
			const size_t m = N - off < blk ? N - off : blk;
			A.tmpBuffer[0] = aL + off; A.tmpBuffer[1] = aR + off;
			B.tmpBuffer[0] = bL + off; B.tmpBuffer[1] = bR + off;
			ExciterProcess(&A, m);
			refProcess(&B, m);
		}
		int ok = eqSameBytes("left", aL, bL, N) & eqSameBytes("right", aR, bR, N);
		if (memcmp(&A.exciter, &B.exciter, sizeof(A.exciter)) != 0) { printf("    DIFFERENT filter state\n"); ok = 0; }
		runs++;
		if (!ok)
		{
			bad++;
			printf("  FAIL  character %d, %s, %s\n", ch, eqSigName[s], c->name);
		}
	}
	printf("%ld runs of %d stereo samples, %ld off\n", runs, N, bad);

	printf("\ncost, shipped setting, music-like, best of 7 passes (ns per stereo sample, this PC)\n");
	printf("  %-10s %8s %8s\n", "character", "old", "new");
	for (int ch = 0; ch < EXCITER_CHAR_COUNT; ch++)
		timing(sL[EQ_MUSIC], sR[EQ_MUSIC], charName[ch], ch);
	failures = bad != 0;
	printf("\n%s (%d failure%s)\n", failures ? "FAILED" : "PASSED", failures, failures == 1 ? "" : "s");
	return failures ? 1 : 0;
}
