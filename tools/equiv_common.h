// Shared by the *_equiv_harness.c files: the test signals and a few helpers.
// Everything is deterministic, so two runs (or two builds) see the same input.
#ifndef EQUIV_COMMON_H
#define EQUIV_COMMON_H
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <math.h>
#include <stdint.h>
#include <time.h>

#ifndef M_PI
#define M_PI 3.14159265358979323846
#endif

static uint32_t eqRng = 0x1234abcdu;
static float eqRand(void)
{
	eqRng ^= eqRng << 13; eqRng ^= eqRng >> 17; eqRng ^= eqRng << 5;
	return (float)(eqRng >> 8) * (1.0f / 8388608.0f) - 1.0f;
}

static double eqNowNs(void)
{
	struct timespec ts;
	clock_gettime(CLOCK_MONOTONIC, &ts);
	return (double)ts.tv_sec * 1e9 + (double)ts.tv_nsec;
}

typedef enum { EQ_MUSIC, EQ_HELD, EQ_HITS, EQ_LOUDSILENT, EQ_NOISE, EQ_TINY, EQ_HOSTILE, EQ_COUNT } EqSig;
static const char *const eqSigName[EQ_COUNT] = { "music-like", "held tones", "drum hits",
	"loud then silence", "full-scale noise", "denormal-level noise", "inf and NaN bursts" };

/* Peaks stay at or under about 0.9, so "full scale" is 1.0 for the tolerances. */
static void eqFill(EqSig s, double fs, float *inL, float *inR, int n)
{
	memset(inL, 0, (size_t)n * sizeof(float));
	memset(inR, 0, (size_t)n * sizeof(float));
	switch (s)
	{
	case EQ_MUSIC:
	{
		float pinkL = 0.0f, pinkR = 0.0f;
		double env[6] = { 0 }, ph[6] = { 0 };
		const double fr[6] = { 55.0, 110.0, 220.0, 440.0, 1320.0, 3520.0 };
		for (int i = 0; i < n; i++)
		{
			if ((i % 12000) == 0)
				env[(unsigned)(eqRand() * 1000.0f + 1000.0f) % 6] = 0.4 + 0.3 * eqRand();
			double v = 0.0;
			for (int k = 0; k < 6; k++)
			{
				ph[k] += 2.0 * M_PI * fr[k] / fs;
				v += env[k] * sin(ph[k]);
				env[k] *= 0.99992;
			}
			pinkL = 0.97f * pinkL + 0.03f * eqRand();
			pinkR = 0.97f * pinkR + 0.03f * eqRand();
			inL[i] = (float)(v * 0.5) + pinkL * 0.4f + 0.01f * eqRand();
			inR[i] = (float)(v * 0.4) + pinkR * 0.4f + 0.01f * eqRand();
		}
		break;
	}
	case EQ_HELD:
		for (int i = 0; i < n; i++)
		{
			const double lvl = (i / 48000) % 2 ? 0.25 : 0.7;
			inL[i] = (float)(lvl * sin(2.0 * M_PI * 110.0 * i / fs) + 0.1 * sin(2.0 * M_PI * 1000.0 * i / fs));
			inR[i] = (float)(lvl * sin(2.0 * M_PI * 6000.0 * i / fs));
		}
		break;
	case EQ_HITS:
		for (int i = 0; i < n; i++)
		{
			const int ph = i % 14400;
			const double e = exp(-ph / 2400.0);
			inL[i] = (float)(0.9 * e * sin(2.0 * M_PI * 90.0 * i / fs) + 0.5 * e * e * eqRand());
			inR[i] = (float)(0.6 * e * sin(2.0 * M_PI * 180.0 * i / fs) + 0.5 * exp(-ph / 300.0) * eqRand());
		}
		break;
	case EQ_LOUDSILENT:
		for (int i = 0; i < n / 3; i++) { inL[i] = 0.9f * eqRand(); inR[i] = 0.9f * eqRand(); }
		break;
	case EQ_NOISE:
		for (int i = 0; i < n; i++) { inL[i] = eqRand(); inR[i] = eqRand(); }
		break;
	case EQ_TINY:
		for (int i = 0; i < n; i++) { inL[i] = 1e-9f * eqRand(); inR[i] = 1e-30f * eqRand(); }
		break;
	case EQ_HOSTILE:
		for (int i = 0; i < n; i++) { inL[i] = 0.5f * eqRand(); inR[i] = 0.5f * eqRand(); }
		for (int i = 20000; i + 3 < n; i += 40000)
		{
			inL[i] = INFINITY; inR[i + 1] = NAN; inL[i + 2] = -INFINITY; inR[i + 3] = 3e38f;
		}
		break;
	default: break;
	}
}

/* 1 when every float is the same bit pattern, else prints the first miss. */
static int eqSameBytes(const char *what, const float *x, const float *y, size_t n)
{
	if (memcmp(x, y, n * sizeof(float)) == 0)
		return 1;
	size_t i = 0;
	while (i < n && memcmp(x + i, y + i, sizeof(float)) == 0) i++;
	printf("    DIFFERENT %s at %zu: %.9g vs %.9g\n", what, i, x[i], y[i]);
	return 0;
}
#endif
