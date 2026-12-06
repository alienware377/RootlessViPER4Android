// Does the sub-harmonic expander still produce the very same samples?
//
//   NDK=$LOCALAPPDATA/Android/Sdk/ndk/<ver>/toolchains/llvm/prebuilt/windows-x86_64/bin
//   J=app/src/main/cpp/libjamesdsp/Main/libjamesdsp/jni/jamesdsp/jdsp
//   $NDK/aarch64-linux-android29-clang -O2 -ftree-vectorize -std=gnu11 -w -I $J \
//       tools/subharmonic_equiv_harness.c $J/Effects/subHarmonic.c tools/lockstub.c -lm -o subharmonic_equiv
//
// refProcess below is SubHarmonicProcess as it was, with the helpers it uses
// copied alongside. The new one runs beside it over a set of settings and
// signals, with the settings changed half way and a switch-off after that, and
// the output and the whole expander state are compared byte for byte.
#include "jdsp_header.h"
#include "equiv_common.h"

#define NS 192000

static JamesDSPLib *A, *B;
static float inL[NS], inR[NS], aL[NS], aR[NS], bL[NS], bR[NS];
static int failures = 0;

/* ---- the code as it was ---------------------------------------------------- */
#define SUBH_PI 3.14159265358979f
#define SUBH_TWO_PI 6.28318530717959f
/* Beyond +60 dBFS or not a number: taken as silence by the analysis. The
   signal itself goes on as it came. */
#define SUBH_INPUT_LIMIT 1000.0f
/* A crossing counts once the band is this far past zero, as a fraction of its
   own level. Enough to ignore ripple and noise riding on the note, little
   enough that a quiet note is still followed. */
#define SUBH_HYSTERESIS 0.25f
/* Below -80 dBFS the band counts as silent and nothing is followed. */
#define SUBH_GATE 1e-4f
/* Notes are followed from here up to one and a half times the band edge. */
#define SUBH_LOWEST_HZ 25.0f
#define SUBH_HIGHEST_HZ 450.0f
/* Sub-harmonics fade out between these two. */
#define SUBH_FADE_LO_HZ 16.0f
#define SUBH_FADE_HI_HZ 24.0f
/* How far each measured half period moves the smoothed one. */
#define SUBH_TRACK 0.35f
/* Below this, filter and follower state is flushed to zero. */
#define SUBH_TINY 1e-20f


/* Direct form I on purpose. The band and output filters are redesigned while
   they run whenever the band is moved, and a transposed form keeps a mix of
   the old and new coefficients in its state: with poles this close to 1 that
   steps the output by about the coefficient change times the signal, an
   audible click on a sub at full level. Here the state is only past samples,
   so the new design simply carries on from them. */
static inline float subhRun(SubHarmonicStage *s, float x)
{
	const float y = s->b0 * x + s->b1 * s->x1 + s->b2 * s->x2 - s->a1 * s->y1 - s->a2 * s->y2;
	s->x2 = s->x1;
	s->x1 = x;
	s->y2 = s->y1;
	s->y1 = y;
	return y;
}

/* How much of each divider the note being followed allows: none of a
   sub-harmonic below 16 Hz, all of one above 24 Hz. */
static void subhUpdateWeights(SubHarmonic *s)
{
	for (int k = 0; k < SUBH_DIVIDERS; k++)
	{
		float w = 0.0f;
		if (s->half > 0.0f)
		{
			const float f = s->fs / (2.0f * s->half * (float)(k + 2));
			w = (f - SUBH_FADE_LO_HZ) * (1.0f / (SUBH_FADE_HI_HZ - SUBH_FADE_LO_HZ));
			if (w < 0.0f) w = 0.0f;
			if (w > 1.0f) w = 1.0f;
		}
		s->lowWeight[k] = w;
	}
}

static void subhClear(SubHarmonic *s)
{
	SubHarmonicStage *all[5] = { &s->band1, &s->band2, &s->track, &s->outHp, &s->outLp };
	for (int i = 0; i < 5; i++)
		all[i]->x1 = all[i]->x2 = all[i]->y1 = all[i]->y2 = 0.0f;
	s->env1 = s->env2 = s->conf = 0.0f;
	s->since = s->sinceGood = s->half = s->lastGap = s->prevGap = 0.0f;
	s->polarity = 0;
	for (int k = 0; k < SUBH_DIVIDERS; k++)
	{
		s->count[k] = 0;
		s->phase[k] = s->refOff[k] = 0.0f;
		s->gain[k] = 0.0f;
	}
	s->mixCur = s->mix;
	s->outCur = 1.0f;
	subhUpdateWeights(s);
}

/* Nothing to add and nothing to trim, so the input can go through untouched. */
static int subhIdle(const SubHarmonic *s)
{
	if (s->outGain != 1.0f || s->outCur != 1.0f)
		return 0;
	if (s->mix == 0.0f && s->mixCur == 0.0f)
		return 1;
	for (int k = 0; k < SUBH_DIVIDERS; k++)
		if (s->amount[k] != 0.0f || s->gain[k] != 0.0f)
			return 0;
	return 1;
}

/* Near 1 a float step smaller than half its spacing rounds to nothing, which
   at these rates leaves a walk stuck about 1.4e-5 short: the output level
   would never get back to exactly 1 and the bit exact idle never return. A
   walk that has stopped moving is taken as there. */
static inline float subhWalk(float cur, float target, float c)
{
	const float next = cur + c * (target - cur);
	return (fabsf(target - next) < 1e-6f || next == cur) ? target : next;
}

static inline float subhFlush(float x)
{
	return fabsf(x) < SUBH_TINY ? 0.0f : x;
}


static void refProcess(JamesDSPLib *jdsp, size_t n)
{
	SubHarmonic *s = &jdsp->subHarmonic;
	if (subhIdle(s))
	{
		s->idle = 1;
		s->fade = 1.0f;
		if (s->fadingOut)
		{
			s->fadingOut = 0;
			jdsp->subHarmonicEnabled = 0;
		}
		return;
	}
	/* Coming back from idle: whatever the filters held then is long stale. */
	if (s->idle)
	{
		subhClear(s);
		s->idle = 0;
	}

	float *left = jdsp->tmpBuffer[0];
	float *right = jdsp->tmpBuffer[1];
	const float fadeStep = s->fadingOut ? -s->fadeStep : s->fadeStep;
	const float twoMaxHalf = 2.0f * s->maxHalf;

	for (size_t i = 0; i < n; i++)
	{
		const float xL = left[i], xR = right[i];
		float mid = 0.5f * (xL + xR);
		/* Written so that NaN fails the test too. */
		if (!(fabsf(mid) <= SUBH_INPUT_LIMIT))
			mid = 0.0f;
		const float b = subhRun(&s->track, subhRun(&s->band2, subhRun(&s->band1, mid)));

		s->env1 += s->envC * (b * b - s->env1);
		s->env2 += s->envC * (s->env1 - s->env2);
		const float amp = sqrtf(2.0f * s->env2);

		if (s->since < 1e6f) s->since += 1.0f;
		if (s->sinceGood < 1e6f) s->sinceGood += 1.0f;
		int newNote = 0;
		if (amp > SUBH_GATE)
		{
			const float h = SUBH_HYSTERESIS * amp;
			const int was = s->polarity;
			int crossed = 0;
			if (was <= 0 && b > h) { s->polarity = 1; crossed = 1; }
			else if (was >= 0 && b < -h) { s->polarity = -1; crossed = 1; }
			if (crossed)
			{
				/* Only gaps that could be half a bass note's cycle move the
				   period; every crossing is counted, though, since skipping
				   one would put the dividers half a cycle out. The period is
				   taken over the last two gaps, a whole cycle, because a
				   bass note with a strong second harmonic spends longer on
				   one side of zero than the other. A cycle far from the
				   period that the one before agrees with is a new note, and
				   the period goes straight to it rather than gliding over a
				   few cycles; anything else is smoothed in. Either way, a
				   period that moved by more than a tenth starts the dividers'
				   phase relation afresh (see below). */
				const float gap = s->since;
				if (was != 0 && gap >= s->minHalf && gap <= s->maxHalf)
				{
					if (s->lastGap > 0.0f)
					{
						const float cyc = 0.5f * (gap + s->lastGap);
						const float before = 0.5f * (s->lastGap + s->prevGap);
						const float old = s->half;
						if (old <= 0.0f)
							s->half = cyc;
						else if (fabsf(cyc - old) > 0.2f * old && s->prevGap > 0.0f &&
								 fabsf(cyc - before) < 0.1f * cyc)
							s->half = cyc;
						else
							s->half += SUBH_TRACK * (cyc - old);
						newNote = old <= 0.0f || fabsf(s->half - old) > 0.1f * old;
						s->sinceGood = 0.0f;
						subhUpdateWeights(s);
					}
					s->prevGap = s->lastGap;
					s->lastGap = gap;
				}
				else
					s->lastGap = s->prevGap = 0.0f;
				s->since = 0.0f;
				for (int k = 0; k < SUBH_DIVIDERS; k++)
					if (++s->count[k] >= 2 * (k + 2))
						s->count[k] = 0;
			}
		}
		/* Sure of a note only while plausible crossings keep coming. A held
		   DC offset or a gap in the bass lets the sub die away. */
		const float sure = (s->half > 0.0f && amp > SUBH_GATE && s->sinceGood < twoMaxHalf) ? 1.0f : 0.0f;
		s->conf = subhWalk(s->conf, sure, s->confC);

		float sub = 0.0f;
		const float half = s->half;
		float frac = half > 0.0f ? s->since / half : 0.0f;
		if (frac > 1.0f) frac = 1.0f;
		for (int k = 0; k < SUBH_DIVIDERS; k++)
		{
			const float g = subhWalk(s->gain[k], s->amount[k] * s->lowWeight[k], s->smoothC);
			s->gain[k] = g;
			if (half <= 0.0f)
				continue;
			/* Where the count says divider N should be: N bass cycles, 2N
			   counted crossings, per cycle of its own. On a new note it
			   carries on from where it is: nothing ties a sub's phase to the
			   note's, only its speed, so rather than chase the old relation
			   at the new speed, which takes cycles off pitch, the relation
			   starts again here. */
			const float N = (float)(k + 2);
			const float w = SUBH_PI / (N * half);
			const float counted = ((float)s->count[k] + frac) * (SUBH_PI / N);
			if (newNote)
			{
				float off = s->phase[k] - counted;
				if (off < 0.0f) off += SUBH_TWO_PI;
				s->refOff[k] = off;
			}
			float target = counted + s->refOff[k];
			if (target >= SUBH_TWO_PI) target -= SUBH_TWO_PI;
			float err = target - s->phase[k];
			if (err > SUBH_PI) err -= SUBH_TWO_PI;
			else if (err < -SUBH_PI) err += SUBH_TWO_PI;
			float inc = w * (1.0f + err * (1.0f / SUBH_PI));
			if (inc < 0.5f * w) inc = 0.5f * w;
			else if (inc > 1.5f * w) inc = 1.5f * w;
			float p = s->phase[k] + inc;
			if (p >= SUBH_TWO_PI) p -= SUBH_TWO_PI;
			s->phase[k] = p;
			if (g != 0.0f)
				sub += g * sinf(p);
		}
		sub *= amp * s->conf;
		sub = subhRun(&s->outLp, subhRun(&s->outHp, sub));

		s->mixCur = subhWalk(s->mixCur, s->mix, s->smoothC);
		s->outCur = subhWalk(s->outCur, s->outGain, s->smoothC);
		float f = s->fade + fadeStep;
		if (f < 0.0f) f = 0.0f;
		if (f > 1.0f) f = 1.0f;
		s->fade = f;
		const float add = sub * s->mixCur * f;
		const float gain = 1.0f + (s->outCur - 1.0f) * f;
		left[i] = (xL + add) * gain;
		right[i] = (xR + add) * gain;
	}

	/* Once per block: a silence would otherwise leave every one of these
	   decaying through the denormal range. */
	SubHarmonicStage *all[5] = { &s->band1, &s->band2, &s->track, &s->outHp, &s->outLp };
	for (int i = 0; i < 5; i++)
	{
		all[i]->x1 = subhFlush(all[i]->x1);
		all[i]->x2 = subhFlush(all[i]->x2);
		all[i]->y1 = subhFlush(all[i]->y1);
		all[i]->y2 = subhFlush(all[i]->y2);
	}
	s->env1 = subhFlush(s->env1);
	s->env2 = subhFlush(s->env2);

	if (s->fadingOut && s->fade <= 0.0f)
	{
		s->fadingOut = 0;
		jdsp->subHarmonicEnabled = 0;
	}
}


/* ---- the comparison --------------------------------------------------------- */
typedef struct { const char *name; float amount[SUBH_DIVIDERS]; float band, mix, outDb; } Set;
static const Set sets[] = {
	{ "octave down",     { 100, 0, 0, 0, 0, 0, 0, 0, 0 }, 120, 100, 0 },
	{ "all dividers",    { 100, 90, 80, 70, 60, 50, 40, 30, 20 }, 150, 100, 0 },
	{ "every other",     { 0, 60, 0, 60, 0, 60, 0, 60, 0 }, 100, 80, -3 },
	{ "wide band, low",  { 80, 80, 0, 0, 0, 0, 0, 0, 0 }, 300, 100, 3 },
	{ "narrow band",     { 50, 50, 50, 0, 0, 0, 0, 0, 0 }, 40, 60, -6 },
	{ "quiet mix",       { 100, 100, 100, 100, 100, 100, 100, 100, 100 }, 200, 25, 0 },
	{ "only trim",       { 0, 0, 0, 0, 0, 0, 0, 0, 0 }, 120, 100, -4 },
};
#define NSETS ((int)(sizeof(sets) / sizeof(sets[0])))

static void apply(JamesDSPLib *j, const Set *s)
{
	SubHarmonicSetParam(j, s->amount, s->band, s->mix, s->outDb);
}

/* A bass line: notes between 40 and 130 Hz with a strong second harmonic and
   a little third, so the crossing counter has real work, plus a few jumps and
   a gap. */
static void fillBass(double fs, float *l, float *r, int n)
{
	static const double notes[] = { 41.2, 55.0, 49.0, 61.7, 73.4, 98.0, 65.4, 82.4, 110.0, 46.2 };
	double ph = 0.0;
	for (int i = 0; i < n; i++)
	{
		const int idx = i / 14400;
		const double f = notes[idx % 10] * (1.0 + 0.004 * sin(2.0 * M_PI * 5.0 * i / fs));
		const double e = exp(-(i % 14400) / 9000.0) * (idx % 7 == 5 ? 0.0 : 1.0);
		ph += 2.0 * M_PI * f / fs;
		const double v = e * (0.6 * sin(ph) + 0.35 * sin(2.0 * ph + 0.7) + 0.1 * sin(3.0 * ph));
		l[i] = (float)v + 0.02f * eqRand();
		r[i] = (float)(0.9 * v) + 0.02f * eqRand();
	}
}

static void timing(const float *srcL, const float *srcR, const Set *st)
{
	double best[2] = { 1e30, 1e30 };
	for (int which = 0; which < 2; which++)
		for (int pass = 0; pass < 5; pass++)
		{
			memset(A, 0, sizeof(*A));
			A->fs = 48000.0f;
			apply(A, st);
			SubHarmonicEnable(A);
			memcpy(aL, srcL, sizeof(aL)); memcpy(aR, srcR, sizeof(aR));
			A->tmpBuffer[0] = aL; A->tmpBuffer[1] = aR;
			const double t0 = eqNowNs();
			if (which) SubHarmonicProcess(A, NS); else refProcess(A, NS);
			const double ns = (eqNowNs() - t0) / NS;
			if (ns < best[which]) best[which] = ns;
		}
	printf("  %-16s %8.1f %8.1f\n", st->name, best[0], best[1]);
}

int main(void)
{
	static float sL[EQ_COUNT + 1][NS], sR[EQ_COUNT + 1][NS];
	static const char *const names[EQ_COUNT + 1] = { "music-like", "held tones", "drum hits", "loud then silence",
		"full-scale noise", "denormal-level noise", "inf and NaN bursts", "bass line" };
	static const size_t blocks[] = { 1024, 64, 333 };
	static const double rates[] = { 48000.0, 44100.0 };
	long runs = 0, bad = 0, active = 0;
	A = calloc(1, sizeof(*A)); B = calloc(1, sizeof(*B));
	printf("== sub-harmonic: new loop against the old one, byte for byte ==\n\n");
	for (int r = 0; r < 2; r++)
	{
		for (int s = 0; s < EQ_COUNT; s++)
			eqFill((EqSig)s, rates[r], sL[s], sR[s], NS);
		fillBass(rates[r], sL[EQ_COUNT], sR[EQ_COUNT], NS);
		for (int s = 0; s <= EQ_COUNT; s++)
		for (int st = 0; st < NSETS; st++)
		{
			memset(A, 0, sizeof(*A)); memset(B, 0, sizeof(*B));
			A->fs = B->fs = (float)rates[r];
			apply(A, &sets[st]); apply(B, &sets[st]);
			SubHarmonicEnable(A); SubHarmonicEnable(B);
			memcpy(aL, sL[s], sizeof(aL)); memcpy(aR, sR[s], sizeof(aR));
			memcpy(bL, sL[s], sizeof(bL)); memcpy(bR, sR[s], sizeof(bR));
			const size_t blk = blocks[(size_t)(s + st + r) % 3];
			for (size_t off = 0; off < NS; off += blk)
			{
				const size_t m = NS - off < blk ? NS - off : blk;
				if (off <= NS / 2 && off + blk > NS / 2)
				{
					apply(A, &sets[(st + 2) % NSETS]); apply(B, &sets[(st + 2) % NSETS]);
				}
				if (off <= 3 * NS / 4 && off + blk > 3 * NS / 4 && st % 2)
				{
					SubHarmonicDisable(A); SubHarmonicDisable(B);
				}
				A->tmpBuffer[0] = aL + off; A->tmpBuffer[1] = aR + off;
				B->tmpBuffer[0] = bL + off; B->tmpBuffer[1] = bR + off;
				SubHarmonicProcess(A, m);
				refProcess(B, m);
			}
			int ok = eqSameBytes("left", aL, bL, NS) & eqSameBytes("right", aR, bR, NS);
			if (memcmp(&A->subHarmonic, &B->subHarmonic, sizeof(A->subHarmonic)) != 0 ||
			    A->subHarmonicEnabled != B->subHarmonicEnabled)
			{
				printf("    DIFFERENT state\n");
				ok = 0;
			}
			runs++;
			if (s == EQ_COUNT)
				for (int i = 0; i < NS; i++)
					active += aL[i] != sL[s][i];
			if (!ok)
			{
				bad++;
				printf("  FAIL  %.0f Hz, %s, then %s, %s\n", rates[r], sets[st].name, sets[(st + 2) % NSETS].name, names[s]);
			}
		}
	}
	printf("%ld runs of %d stereo samples, %ld off\n", runs, NS, bad);
	printf("the sub is audible in %ld of the bass-line output samples, so the dividers are running\n", active);

	printf("\ncost, bass line, best of 5 passes (ns per stereo sample, this PC)\n");
	printf("  %-16s %8s %8s\n", "setting", "old", "new");
	for (int st = 0; st < NSETS; st++)
		timing(sL[EQ_COUNT], sR[EQ_COUNT], &sets[st]);
	failures = bad != 0;
	printf("\n%s (%d failure%s)\n", failures ? "FAILED" : "PASSED", failures, failures == 1 ? "" : "s");
	return failures ? 1 : 0;
}
