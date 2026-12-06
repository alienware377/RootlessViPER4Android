// Does the tape effect still produce the very same samples?
//
//   NDK=$LOCALAPPDATA/Android/Sdk/ndk/<ver>/toolchains/llvm/prebuilt/windows-x86_64/bin
//   J=app/src/main/cpp/libjamesdsp/Main/libjamesdsp/jni/jamesdsp/jdsp
//   $NDK/aarch64-linux-android29-clang -O2 -ftree-vectorize -std=gnu11 -w -I $J \
//       tools/tape_equiv_harness.c $J/Effects/tape.c tools/lockstub.c -lm -o tape_equiv
//
// refProcess is TapeProcess as it was (tapeRead and tapeRun copied with it).
// The new one runs beside it with wow and flutter on and off in every
// combination, and a switch-off half way to cover the fade, and the output and
// the whole tape state are compared byte for byte.
#include "jdsp_header.h"
#include "equiv_common.h"

#define N 96000

static JamesDSPLib *A, *B;
static float inL[N], inR[N], aL[N], aR[N], bL[N], bR[N];
static int failures = 0;

static float refRun(TapeStage *s, int ch, float x)
{
	const float y = s->b0 * x + s->z1[ch];
	s->z1[ch] = s->b1 * x - s->a1 * y + s->z2[ch];
	s->z2[ch] = s->b2 * x - s->a2 * y;
	return y;
}
static inline float refRead(const float *line, int widx, float offset)
{
	float readPos = (float)widx - offset;
	while (readPos < 0.0f) readPos += (float)TAPE_LINE;
	const int ip = (int)readPos;
	const float frac = readPos - (float)ip;
	const int i0 = ip & (TAPE_LINE - 1);
	const int i1 = (ip + 1) & (TAPE_LINE - 1);
	return line[i0] * (1.0f - frac) + line[i1] * frac;
}

static void refProcess(JamesDSPLib *jdsp, size_t n)
{
	Tape *t = &jdsp->tape;
	if (t->mix <= 0.0f || t->transparent)
	{
		if (t->fadingOut)
		{
			t->fadingOut = 0;
			t->wetGain = 0.0f;
			jdsp->tapeEnabled = 0;
		}
		return;
	}
	float *left = jdsp->tmpBuffer[0];
	float *right = jdsp->tmpBuffer[1];
	const float inv = 1.0f / t->drive;
	for (size_t i = 0; i < n; i++)
	{
		const float dry[2] = { left[i], right[i] };
		float wetAmount;
		if (t->filled < (int)t->base)
		{
			t->filled++;
			t->wetGain = 0.0f;
			wetAmount = 0.0f;
		}
		else
		{
			const float step = 1.0f / (float)t->fadeLen;
			const float target = t->fadingOut ? 0.0f : 1.0f;
			if (t->wetGain < target)
			{
				t->wetGain += step;
				if (t->wetGain > target) t->wetGain = target;
			}
			else if (t->wetGain > target)
			{
				t->wetGain -= step;
				if (t->wetGain < target) t->wetGain = target;
			}
			wetAmount = t->mix * t->wetGain;
		}
		t->wowPhase += t->wowInc;
		if (t->wowPhase > 2.0f * (float)M_PI) t->wowPhase -= 2.0f * (float)M_PI;
		t->flutterPhase += t->flutterInc;
		if (t->flutterPhase > 2.0f * (float)M_PI) t->flutterPhase -= 2.0f * (float)M_PI;
		const float offset = t->base
			+ t->wowDepth * sinf(t->wowPhase)
			+ t->flutterDepth * sinf(t->flutterPhase);
		for (int ch = 0; ch < 2; ch++)
		{
			t->line[ch][t->widx] = dry[ch];
			float y = refRead(t->line[ch], t->widx, offset);
			if (t->saturation > 0.0f)
			{
				const float xd = y * t->drive;
				const float sat = (xd / (1.0f + fabsf(xd))) * inv;
				y = y * (1.0f - t->saturation) + sat * t->saturation;
			}
			y = refRun(&t->biasShelf, ch, y);
			y = refRun(&t->headBump, ch, y);
			if (wetAmount >= 1.0f) (ch ? right : left)[i] = y;
			else (ch ? right : left)[i] = dry[ch] + (y - dry[ch]) * wetAmount;
		}
		t->widx = (t->widx + 1) & (TAPE_LINE - 1);
	}
	if (t->fadingOut && t->wetGain <= 0.0f)
	{
		t->fadingOut = 0;
		jdsp->tapeEnabled = 0;
	}
}

typedef struct { const char *name; float wow, flutter, sat, bias, bump, mix; } Set;
static const Set sets[] = {
	{ "shipped",           25, 30, 35, -20, 3, 100 },
	{ "wow only",          40,  0, 20,   0, 0, 100 },
	{ "flutter only",       0, 55, 20,   0, 0, 100 },
	{ "neither, sat",       0,  0, 60,   0, 0, 100 },
	{ "neither, bias",      0,  0,  0,  30, 0, 100 },
	{ "neither, bump",      0,  0,  0,   0, 6,  70 },
	{ "full",             100,100,100,-100, 9, 100 },
	{ "partial mix",       30, 30, 30,  10, 2,  40 },
};
#define NSETS ((int)(sizeof(sets) / sizeof(sets[0])))

static void apply(JamesDSPLib *j, const Set *s)
{
	TapeSetParam(j, s->wow, s->flutter, s->sat, s->bias, s->bump, s->mix);
}

static void timing(const float *srcL, const float *srcR, const Set *st)
{
	double best[2] = { 1e30, 1e30 };
	for (int which = 0; which < 2; which++)
		for (int pass = 0; pass < 7; pass++)
		{
			memset(A, 0, sizeof(*A));
			A->fs = 48000.0f;
			apply(A, st);
			TapeEnable(A);
			memcpy(aL, srcL, sizeof(aL)); memcpy(aR, srcR, sizeof(aR));
			A->tmpBuffer[0] = aL; A->tmpBuffer[1] = aR;
			const double t0 = eqNowNs();
			if (which) TapeProcess(A, N); else refProcess(A, N);
			const double ns = (eqNowNs() - t0) / N;
			if (ns < best[which]) best[which] = ns;
		}
	printf("  %-16s %8.1f %8.1f\n", st->name, best[0], best[1]);
}

int main(void)
{
	static float sL[EQ_COUNT][N], sR[EQ_COUNT][N];
	static const size_t blocks[] = { 1024, 64, 333 };
	static const double rates[] = { 48000.0, 44100.0 };
	long runs = 0, bad = 0;
	A = calloc(1, sizeof(*A)); B = calloc(1, sizeof(*B));
	printf("== tape: new loop against the old one, byte for byte ==\n\n");
	for (int s = 0; s < EQ_COUNT; s++)
		eqFill((EqSig)s, 48000.0, sL[s], sR[s], N);
	for (int r = 0; r < 2; r++)
	for (int s = 0; s < EQ_COUNT; s++)
	for (int st = 0; st < NSETS; st++)
	{
		memset(A, 0, sizeof(*A)); memset(B, 0, sizeof(*B));
		A->fs = B->fs = (float)rates[r];
		apply(A, &sets[st]); apply(B, &sets[st]);
		TapeEnable(A); TapeEnable(B);
		memcpy(aL, sL[s], sizeof(aL)); memcpy(aR, sR[s], sizeof(aR));
		memcpy(bL, sL[s], sizeof(bL)); memcpy(bR, sR[s], sizeof(bR));
		const size_t blk = blocks[(size_t)(s + st + r) % 3];
		for (size_t off = 0; off < N; off += blk)
		{
			const size_t m = N - off < blk ? N - off : blk;
			if (off <= N / 2 && off + blk > N / 2)
			{
				/* New settings, then a switch-off that has to fade out. */
				apply(A, &sets[(st + 3) % NSETS]); apply(B, &sets[(st + 3) % NSETS]);
			}
			if (off <= 3 * N / 4 && off + blk > 3 * N / 4 && st % 2)
			{
				TapeDisable(A); TapeDisable(B);
			}
			A->tmpBuffer[0] = aL + off; A->tmpBuffer[1] = aR + off;
			B->tmpBuffer[0] = bL + off; B->tmpBuffer[1] = bR + off;
			TapeProcess(A, m);
			refProcess(B, m);
		}
		int ok = eqSameBytes("left", aL, bL, N) & eqSameBytes("right", aR, bR, N);
		if (memcmp(&A->tape, &B->tape, sizeof(A->tape)) != 0 || A->tapeEnabled != B->tapeEnabled)
		{
			printf("    DIFFERENT state\n");
			ok = 0;
		}
		runs++;
		if (!ok)
		{
			bad++;
			printf("  FAIL  %.0f Hz, %s, then %s, %s\n", rates[r], sets[st].name, sets[(st + 3) % NSETS].name, eqSigName[s]);
		}
	}
	printf("%ld runs of %d stereo samples, %ld off\n", runs, N, bad);

	printf("\ncost, music-like, best of 7 passes (ns per stereo sample, this PC)\n");
	printf("  %-16s %8s %8s\n", "setting", "old", "new");
	for (int st = 0; st < NSETS; st++)
		timing(sL[EQ_MUSIC], sR[EQ_MUSIC], &sets[st]);
	failures = bad != 0;
	printf("\n%s (%d failure%s)\n", failures ? "FAILED" : "PASSED", failures, failures == 1 ? "" : "s");
	return failures ? 1 : 0;
}
