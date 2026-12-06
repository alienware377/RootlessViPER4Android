// Does the impact shaper still produce the very same samples?
//
//   NDK=$LOCALAPPDATA/Android/Sdk/ndk/<ver>/toolchains/llvm/prebuilt/windows-x86_64/bin
//   J=app/src/main/cpp/libjamesdsp/Main/libjamesdsp/jni/jamesdsp/jdsp
//   $NDK/aarch64-linux-android29-clang -O2 -ftree-vectorize -std=gnu11 -w -I $J \
//       tools/transient_equiv_harness.c $J/Effects/transient.c tools/lockstub.c -lm -o transient_equiv
//
// TransientProcess skips the log and the pow while both follower pairs sit
// inside the dead zone. That has to change nothing at all, so this keeps a
// copy of the loop as it was before (refProcess below, same arithmetic line for
// line) and compares the two byte for byte, samples and follower state, on
// music-like, held, percussive, silent and hostile input, at several settings
// and block sizes.
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <math.h>
#include <stdint.h>
#include <time.h>
#include "jdsp_header.h"

#define N 192000

static JamesDSPLib A, B;
static float inL[N], inR[N];
static float aL[N], aR[N], bL[N], bR[N];
static int failures = 0;

static uint32_t rng = 0x1234abcdu;
static float frand(void)
{
	rng ^= rng << 13; rng ^= rng >> 17; rng ^= rng << 5;
	return (float)(rng >> 8) * (1.0f / 8388608.0f) - 1.0f;
}

/* ---- the loop as it was ------------------------------------------------- */
#define TRANS_DEADZONE_DB 2.5f
static float refRun(TransientStage *s, int ch, float x)
{
	const float y = s->b0 * x + s->z1[ch];
	s->z1[ch] = s->b1 * x - s->a1 * y + s->z2[ch];
	s->z2[ch] = s->b2 * x - s->a2 * y;
	return y;
}
static float refFollow(float env, float mag, float attC, float relC)
{
	const float c = mag > env ? attC : relC;
	return mag + c * (env - mag);
}
static void refProcess(JamesDSPLib *jdsp, size_t n)
{
	Transient *t = &jdsp->transient;
	if (t->mix <= 0.0f || t->transparent)
		return;
	float *left = jdsp->tmpBuffer[0];
	float *right = jdsp->tmpBuffer[1];
	for (size_t i = 0; i < n; i++)
	{
		const float dryL = left[i], dryR = right[i];
		const float lo_l = refRun(&t->split[0], 0, dryL);
		const float hi_l = refRun(&t->split[1], 0, dryL);
		const float lo_r = refRun(&t->split[0], 1, dryR);
		const float hi_r = refRun(&t->split[1], 1, dryR);
		const float bandL[TRANSIENT_BANDS] = { lo_l, hi_l - lo_l, dryL - hi_l };
		const float bandR[TRANSIENT_BANDS] = { lo_r, hi_r - lo_r, dryR - hi_r };
		float wetL = 0.0f, wetR = 0.0f;
		for (int k = 0; k < TRANSIENT_BANDS; k++)
		{
			TransientBand *b = &t->band[k];
			const float mono = fabsf((bandL[k] + bandR[k]) * 0.5f);
			b->envAtkFast = refFollow(b->envAtkFast, mono, b->atkFastC, b->atkRelC);
			b->envAtkSlow = refFollow(b->envAtkSlow, mono, b->atkSlowC, b->atkRelC);
			b->envSusFast = refFollow(b->envSusFast, mono, b->susAttC, b->susFastC);
			b->envSusSlow = refFollow(b->envSusSlow, mono, b->susAttC, b->susSlowC);
			float gainDb = 0.0f;
			if (b->attack != 0.0f)
			{
				const float fast = b->envAtkFast > 1e-7f ? b->envAtkFast : 1e-7f;
				const float slow = b->envAtkSlow > 1e-7f ? b->envAtkSlow : 1e-7f;
				const float d = 20.0f * log10f(fast / slow) - TRANS_DEADZONE_DB;
				if (d > 0.0f) gainDb += b->attack * d;
			}
			if (b->sustain != 0.0f)
			{
				const float fast = b->envSusFast > 1e-7f ? b->envSusFast : 1e-7f;
				const float slow = b->envSusSlow > 1e-7f ? b->envSusSlow : 1e-7f;
				const float d = 20.0f * log10f(slow / fast) - TRANS_DEADZONE_DB;
				if (d > 0.0f) gainDb += b->sustain * d;
			}
			if (gainDb > t->rangeDb) gainDb = t->rangeDb;
			if (gainDb < -t->rangeDb) gainDb = -t->rangeDb;
			b->gainDb = gainDb;
			const float g = gainDb == 0.0f ? 1.0f : powf(10.0f, gainDb * 0.05f);
			wetL += bandL[k] * g;
			wetR += bandR[k] * g;
		}
		if (t->mix >= 1.0f)
		{
			left[i] = wetL;
			right[i] = wetR;
		}
		else
		{
			left[i] = dryL + (wetL - dryL) * t->mix;
			right[i] = dryR + (wetR - dryR) * t->mix;
		}
	}
}

/* ---- signals ------------------------------------------------------------ */
typedef enum { SIG_MUSIC, SIG_HELD, SIG_HITS, SIG_LOUDSILENT, SIG_NOISE, SIG_TINY, SIG_HOSTILE, SIG_COUNT } Sig;
static const char *sigName[SIG_COUNT] = { "music-like", "held tones", "drum hits", "loud then silence",
	"full-scale noise", "denormal-level noise", "inf and NaN bursts" };

static void fill(Sig s, double fs)
{
	memset(inL, 0, sizeof(inL));
	memset(inR, 0, sizeof(inR));
	switch (s)
	{
	case SIG_MUSIC:
	{
		float pinkL = 0.0f, pinkR = 0.0f;
		double env[6] = { 0 }, ph[6] = { 0 };
		const double fr[6] = { 55.0, 110.0, 220.0, 440.0, 1320.0, 3520.0 };
		for (int i = 0; i < N; i++)
		{
			if ((i % 12000) == 0)
				env[(unsigned)(frand() * 1000.0f + 1000.0f) % 6] = 0.4 + 0.3 * frand();
			double v = 0.0;
			for (int k = 0; k < 6; k++)
			{
				ph[k] += 2.0 * M_PI * fr[k] / fs;
				v += env[k] * sin(ph[k]);
				env[k] *= 0.99992;
			}
			pinkL = 0.97f * pinkL + 0.03f * frand();
			pinkR = 0.97f * pinkR + 0.03f * frand();
			inL[i] = (float)(v * 0.5) + pinkL * 0.4f + 0.01f * frand();
			inR[i] = (float)(v * 0.4) + pinkR * 0.4f + 0.01f * frand();
		}
		break;
	}
	case SIG_HELD:
		for (int i = 0; i < N; i++)
		{
			const double lvl = (i / 48000) % 2 ? 0.25 : 0.7;
			inL[i] = (float)(lvl * sin(2.0 * M_PI * 110.0 * i / fs) + 0.1 * sin(2.0 * M_PI * 1000.0 * i / fs));
			inR[i] = (float)(lvl * sin(2.0 * M_PI * 6000.0 * i / fs));
		}
		break;
	case SIG_HITS:
		for (int i = 0; i < N; i++)
		{
			const int ph = i % 14400;
			const double e = exp(-ph / 2400.0);
			inL[i] = (float)(0.9 * e * sin(2.0 * M_PI * 90.0 * i / fs) + 0.5 * e * e * frand());
			inR[i] = (float)(0.6 * e * sin(2.0 * M_PI * 180.0 * i / fs) + 0.5 * exp(-ph / 300.0) * frand());
		}
		break;
	case SIG_LOUDSILENT:
		for (int i = 0; i < N / 3; i++)
		{
			inL[i] = 0.9f * frand();
			inR[i] = 0.9f * frand();
		}
		break;
	case SIG_NOISE:
		for (int i = 0; i < N; i++) { inL[i] = frand(); inR[i] = frand(); }
		break;
	case SIG_TINY:
		for (int i = 0; i < N; i++) { inL[i] = 1e-9f * frand(); inR[i] = 1e-30f * frand(); }
		break;
	case SIG_HOSTILE:
		for (int i = 0; i < N; i++) { inL[i] = 0.5f * frand(); inR[i] = 0.5f * frand(); }
		for (int i = 20000; i < N; i += 40000)
		{
			inL[i] = INFINITY; inR[i + 1] = NAN; inL[i + 2] = -INFINITY; inR[i + 3] = 3e38f;
		}
		break;
	default: break;
	}
}

typedef struct
{
	const char *name;
	float fl, fh, al, sl, am, sm, ah, sh, range, mix;
} Setting;

static const Setting settings[] = {
	{ "shipped",          200, 3000,  45, -20,  30, -15,   0,   0,  6, 100 },
	{ "attack only",      200, 3000,  60,   0,  60,   0,  60,   0, 12, 100 },
	{ "sustain only",     200, 3000,   0, -70,   0, -70,   0, -70, 12, 100 },
	{ "extreme",           60, 1000, 100, 100, 100,-100,-100, 100, 24, 100 },
	{ "partial mix",      500, 6000,  35, -35,  35, -35,  35, -35,  9,  40 },
	{ "tiny amounts",     200, 3000,   0.01f, 0, 0, 0.02f, 0, 0, 24, 100 },
};

static int sameBytes(const char *what, const float *x, const float *y, size_t n)
{
	if (memcmp(x, y, n * sizeof(float)) == 0)
		return 1;
	size_t i = 0;
	while (i < n && memcmp(x + i, y + i, sizeof(float)) == 0) i++;
	printf("    DIFFERENT %s at %zu: %.9g vs %.9g\n", what, i, x[i], y[i]);
	return 0;
}

static int sameState(void)
{
	for (int k = 0; k < TRANSIENT_BANDS; k++)
	{
		const TransientBand *x = &A.transient.band[k], *y = &B.transient.band[k];
		if (memcmp(&x->envAtkFast, &y->envAtkFast, sizeof(float)) || memcmp(&x->envAtkSlow, &y->envAtkSlow, sizeof(float)) ||
		    memcmp(&x->envSusFast, &y->envSusFast, sizeof(float)) || memcmp(&x->envSusSlow, &y->envSusSlow, sizeof(float)) ||
		    memcmp(&x->gainDb, &y->gainDb, sizeof(float)))
			return 0;
	}
	return memcmp(A.transient.split, B.transient.split, sizeof(A.transient.split)) == 0;
}

static double nowNs(void)
{
	struct timespec ts;
	clock_gettime(CLOCK_MONOTONIC, &ts);
	return (double)ts.tv_sec * 1e9 + (double)ts.tv_nsec;
}

/* Best of several passes, ns per stereo sample, for the old loop and the new. */
static void timing(void)
{
	printf("\ncost, shipped setting, best of 7 passes (ns per stereo sample, this PC)\n");
	printf("  %-22s %8s %8s\n", "signal", "old", "new");
	for (int sg = 0; sg < SIG_HOSTILE; sg++)
	{
		fill((Sig)sg, 48000.0);
		double best[2] = { 1e30, 1e30 };
		for (int which = 0; which < 2; which++)
		{
			for (int pass = 0; pass < 7; pass++)
			{
				memset(&A, 0, sizeof(A));
				A.fs = 48000.0f;
				const Setting *c = &settings[0];
				TransientSetParam(&A, c->fl, c->fh, c->al, c->sl, c->am, c->sm, c->ah, c->sh, c->range, c->mix);
				TransientEnable(&A);
				memcpy(aL, inL, sizeof(aL)); memcpy(aR, inR, sizeof(aR));
				A.tmpBuffer[0] = aL; A.tmpBuffer[1] = aR;
				const double t0 = nowNs();
				if (which) TransientProcess(&A, N); else refProcess(&A, N);
				const double ns = (nowNs() - t0) / N;
				if (ns < best[which]) best[which] = ns;
			}
		}
		printf("  %-22s %8.1f %8.1f\n", sigName[sg], best[0], best[1]);
	}
}

int main(void)
{
	static const double rates[] = { 48000.0, 44100.0, 96000.0 };
	static const size_t blocks[] = { 1024, 64, 333 };
	long compared = 0, blocksRun = 0;
	printf("== impact: new loop against the old one, byte for byte ==\n\n");
	for (size_t r = 0; r < 3; r++)
	for (int sg = 0; sg < SIG_COUNT; sg++)
	{
		fill((Sig)sg, rates[r]);
		for (size_t st = 0; st < sizeof(settings) / sizeof(settings[0]); st++)
		{
			const Setting *c = &settings[st];
			memset(&A, 0, sizeof(A)); memset(&B, 0, sizeof(B));
			A.fs = B.fs = (float)rates[r];
			TransientSetParam(&A, c->fl, c->fh, c->al, c->sl, c->am, c->sm, c->ah, c->sh, c->range, c->mix);
			TransientSetParam(&B, c->fl, c->fh, c->al, c->sl, c->am, c->sm, c->ah, c->sh, c->range, c->mix);
			TransientEnable(&A); TransientEnable(&B);
			memcpy(aL, inL, sizeof(aL)); memcpy(aR, inR, sizeof(aR));
			memcpy(bL, inL, sizeof(bL)); memcpy(bR, inR, sizeof(bR));
			const size_t blk = blocks[(r + st) % 3];
			for (size_t off = 0; off < N; off += blk)
			{
				const size_t m = N - off < blk ? N - off : blk;
				A.tmpBuffer[0] = aL + off; A.tmpBuffer[1] = aR + off;
				B.tmpBuffer[0] = bL + off; B.tmpBuffer[1] = bR + off;
				TransientProcess(&A, m);
				refProcess(&B, m);
				blocksRun++;
			}
			int ok = sameBytes("left", aL, bL, N) & sameBytes("right", aR, bR, N);
			if (!sameState()) { printf("    DIFFERENT follower state\n"); ok = 0; }
			compared += N;
			if (!ok)
			{
				printf("  FAIL  %.0f Hz, %s, %s\n", rates[r], sigName[sg], c->name);
				failures++;
			}
		}
	}
	printf("%ld stereo samples compared in %ld blocks\n", compared, blocksRun);
	timing();
	printf("\n%s (%d failure%s)\n", failures ? "FAILED" : "PASSED", failures, failures == 1 ? "" : "s");
	return failures ? 1 : 0;
}
