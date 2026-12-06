// Does the echo still produce the very same samples?
//
//   NDK=$LOCALAPPDATA/Android/Sdk/ndk/<ver>/toolchains/llvm/prebuilt/windows-x86_64/bin
//   J=app/src/main/cpp/libjamesdsp/Main/libjamesdsp/jni/jamesdsp/jdsp
//   $NDK/aarch64-linux-android29-clang -O2 -ftree-vectorize -std=gnu11 -w -I $J \
//       tools/echo_equiv_harness.c $J/Effects/echodelay.c -lm -o echo_equiv
//
// refProcess is EchoDelayProcess as it was, helpers included. The new one runs
// beside it over a set of settings with and without modulation (rate zero
// too), switching settings half way so phase and filter state carry across,
// and the output, the delay lines and the filter state are compared byte for
// byte.
#include "jdsp_header.h"
#include "equiv_common.h"

#define N 96000
#define ECHO_MASK (ECHO_BUFLEN - 1)
#define ECHO_APMASK (ECHO_APLEN - 1)

static JamesDSPLib A, B;
static int lockCalls = 0, unlockCalls = 0, lockDepth = 0, lockMaxDepth = 0;
void jdsp_lock(JamesDSPLib *j) { (void)j; lockCalls++; if (++lockDepth > lockMaxDepth) lockMaxDepth = lockDepth; }
void jdsp_unlock(JamesDSPLib *j) { (void)j; unlockCalls++; lockDepth--; }
static float inL[N], inR[N], aL[N], aR[N], bL[N], bR[N];
static int failures = 0;

/* ---- the code as it was --------------------------------------------------- */
static inline float refRead(const float *buf, float pos)
{
	int i0 = (int)pos;
	float fr = pos - (float)i0;
	int i1 = (i0 + 1) & ECHO_MASK;
	return buf[i0 & ECHO_MASK] * (1.0f - fr) + buf[i1] * fr;
}
static inline float refSvf(EchoDelay *e, int ch, float x)
{
	if (e->filterType == 3)
		return x;
	float v3 = x - e->svfIc2[ch];
	float v1 = e->svfA1 * e->svfIc1[ch] + e->svfA2 * v3;
	float v2 = e->svfIc2[ch] + e->svfA2 * e->svfIc1[ch] + e->svfA3 * v3;
	e->svfIc1[ch] = 2.0f * v1 - e->svfIc1[ch];
	e->svfIc2[ch] = 2.0f * v2 - e->svfIc2[ch];
	if (e->filterType == 0) return v2;
	if (e->filterType == 1) return x - e->svfK * v1 - v2;
	return v1;
}
static inline float refDistort(EchoDelay *e, float x)
{
	if (e->distLevel <= 0.0001f)
		return x;
	float drive = 1.0f + e->distLevel * 8.0f;
	float bias = e->symmetry * 0.5f;
	float y = (x + bias) * drive;
	float out;
	if (e->distMode == 0)
	{
		float k = e->knee;
		float a = fabsf(y);
		if (a <= 1.0f - k)
			out = y;
		else
		{
			float over = a - (1.0f - k);
			float shaped = (1.0f - k) + k * (1.0f - expf(-over / (k + 1e-6f)));
			out = (y < 0.0f) ? -shaped : shaped;
		}
	}
	else
	{
		float k = 0.5f + e->knee * 2.0f;
		out = tanhf(y * k) / tanhf(k);
	}
	return (out / drive) - bias;
}
static inline float refCrush(EchoDelay *e, float x)
{
	if (e->bitLevels >= 8388608.0f)
		return x;
	return roundf(x * e->bitLevels) / e->bitLevels;
}

static void refProcess(JamesDSPLib *jdsp, size_t n)
{
	EchoDelay *e = &jdsp->echoDelay;
	size_t i;
	if (!jdsp->tmpBuffer[0] || !jdsp->tmpBuffer[1])
		return;
	if (!e->bufL || !e->bufR)
		return;
	if (e->model == 3)
		return;
	for (i = 0; i < n; i++)
	{
		int w = e->widx;
		float inL = jdsp->tmpBuffer[0][i];
		float inR = jdsp->tmpBuffer[1][i];
		float prev = e->delaySamples;
		e->delaySamples = e->targetDelay +
			(e->delaySamples - e->targetDelay) * e->smoothCoeff;
		if (e->keepPitch && fabsf(e->delaySamples - e->targetDelay) > 1.0f)
		{
			e->delaySamples = e->targetDelay;
			e->xfade = 1.0f;
			e->xfadePos = prev;
		}
		float lfo = sinf(e->modPhase);
		float modT = lfo * e->modTime;
		if (e->modCutoff > 0.0001f)
			EchoDelayUpdateFilter(e, e->cutoffHz * powf(2.0f, lfo * e->modCutoff * 2.0f));
		float dL = e->delaySamples + modT;
		float dR = e->delaySamples * (1.0f + 0.35f * e->stereoSpread)
			+ e->offsetSamples - modT;
		if (dL < 2.0f) dL = 2.0f;
		if (dR < 2.0f) dR = 2.0f;
		float posL = (float)w - dL; if (posL < 0.0f) posL += ECHO_BUFLEN;
		float posR = (float)w - dR; if (posR < 0.0f) posR += ECHO_BUFLEN;
		float echoL = refRead(e->bufL, posL);
		float echoR = refRead(e->bufR, posR);
		if (e->xfade > 0.0f)
		{
			float oldPos = (float)w - e->xfadePos;
			if (oldPos < 0.0f) oldPos += ECHO_BUFLEN;
			float oL = refRead(e->bufL, oldPos);
			float oR = refRead(e->bufR, oldPos);
			echoL = echoL * (1.0f - e->xfade) + oL * e->xfade;
			echoR = echoR * (1.0f - e->xfade) + oR * e->xfade;
			e->xfade -= 1.0f / (0.02f * e->fs);
			if (e->xfade < 0.0f) e->xfade = 0.0f;
		}
		if (e->diffusion > 0.0f)
		{
			int aw = w & ECHO_APMASK;
			int dl = e->diffDelay;
			int dr = (int)(e->diffDelay * (1.0f + e->spread * 0.6f));
			if (dr >= ECHO_APLEN) dr = ECHO_APLEN - 1;
			if (dr < 1) dr = 1;
			int pl = aw - dl; if (pl < 0) pl += ECHO_APLEN;
			int pr = aw - dr; if (pr < 0) pr += ECHO_APLEN;
			float apL = e->apL[pl & ECHO_APMASK];
			float apR = e->apR[pr & ECHO_APMASK];
			float xL = echoL + e->diffusion * apL;
			float xR = echoR + e->diffusion * apR;
			e->apL[aw] = xL;
			e->apR[aw] = xR;
			echoL = apL - e->diffusion * xL;
			echoR = apR - e->diffusion * xR;
		}
		echoL = refSvf(e, 0, echoL);
		echoR = refSvf(e, 1, echoR);
		if (e->srStep < 0.999f)
		{
			e->srPhase += e->srStep;
			if (e->srPhase >= 1.0f)
			{
				e->srPhase -= 1.0f;
				e->srHoldL = echoL;
				e->srHoldR = echoR;
			}
			echoL = e->srHoldL;
			echoR = e->srHoldR;
		}
		echoL = refCrush(e, echoL);
		echoR = refCrush(e, echoR);
		echoL = refDistort(e, echoL);
		echoR = refDistort(e, echoR);
		float fbL, fbR;
		if (e->model == 0)
		{
			float m = (echoL + echoR) * 0.5f;
			echoL = m; echoR = m;
			fbL = m; fbR = m;
		}
		else if (e->model == 2)
		{
			fbL = echoR;
			fbR = echoL;
		}
		else
		{
			fbL = echoL;
			fbR = echoR;
		}
		float wrL = inL * e->inputLevel + fbL * e->feedback;
		float wrR = inR * e->inputLevel + fbR * e->feedback;
		if (!isfinite(wrL) || !isfinite(wrR))
		{
			if (!isfinite(wrL)) wrL = 0.0f;
			if (!isfinite(wrR)) wrR = 0.0f;
			e->svfIc1[0] = e->svfIc2[0] = e->svfIc1[1] = e->svfIc2[1] = 0.0f;
		}
		e->bufL[w] = wrL;
		e->bufR[w] = wrR;
		e->toneZL = echoL + (e->toneZL - echoL) * e->toneCoeff;
		e->toneZR = echoR + (e->toneZR - echoR) * e->toneCoeff;
		float toneL, toneR;
		if (e->tone > 0.001f)      { toneL = echoL - e->toneZL * (e->tone * 0.9f);
		                             toneR = echoR - e->toneZR * (e->tone * 0.9f); }
		else if (e->tone < -0.001f) { toneL = e->toneZL; toneR = e->toneZR; }
		else                        { toneL = echoL;     toneR = echoR; }
		float outL = inL * e->dry + toneL * e->wet;
		float outR = inR * e->dry + toneR * e->wet;
		jdsp->tmpBuffer[0][i] = isfinite(outL) ? outL : inL;
		jdsp->tmpBuffer[1][i] = isfinite(outR) ? outR : inR;
		e->modPhase += e->modInc;
		if (e->modPhase > 6.28318530717959f)
			e->modPhase -= 6.28318530717959f;
		e->widx = (w + 1) & ECHO_MASK;
	}
}

/* ---- settings -------------------------------------------------------------- */
typedef struct
{
	const char *name;
	float in, time, smooth, offset; int keep, model; float stereo, fb, cutoff, res; int ftype;
	float srate, bits, mrate, mtime, mcut, diff, spread; int dmode; float dlevel, knee, sym, tone, wet, dry;
} Set;
static const Set sets[] = {
	{ "no modulation",      100, 350, 20, 0, 0, 1, 50, 40, 12000, 10, 0, 100, 24, 0, 0, 0, 0, 0, 1, 0, 50, 0, 0, 35, 100 },
	{ "time only",          100, 220, 20, 5, 0, 1, 50, 45, 9000, 10, 0, 100, 24, 0.8f, 60, 0, 0, 0, 1, 0, 50, 0, 0, 35, 100 },
	{ "cutoff only",        100, 300, 10, 0, 0, 1, 70, 50, 3000, 30, 0, 100, 24, 5, 0, 80, 0, 0, 1, 0, 50, 0, 0, 40, 100 },
	{ "both, band pass",    100, 180, 30, 0, 0, 2, 80, 50, 2500, 40, 2, 100, 24, 10, 100, 100, 40, 30, 1, 0, 50, 0, 0, 40, 90 },
	{ "static lfo",         100, 260, 20, 0, 0, 1, 50, 40, 5000, 10, 0, 100, 24, 0, 50, 50, 0, 0, 1, 0, 50, 0, 0, 35, 100 },
	{ "crushed, keep",      100, 400, 60, 0, 1, 1, 30, 55, 7000, 20, 0, 30, 8, 0, 0, 0, 20, 0, 0, 40, 40, 10, 20, 40, 100 },
	{ "tone, tanh, mono",   100, 150, 15, 0, 0, 0, 50, 40, 8000, 10, 0, 100, 24, 0.3f, 40, 0, 0, 0, 1, 60, 50, 10, 50, 40, 100 },
	{ "high pass, ping",    100, 340, 20, 0, 0, 2, 50, 35, 1500, 25, 1, 100, 24, 2, 0, 100, 0, 0, 1, 0, 50, 0, -40, 35, 100 },
	{ "pass through",       100, 250, 20, 0, 0, 1, 50, 40, 12000, 10, 3, 100, 24, 3, 70, 60, 0, 0, 1, 0, 50, 0, 0, 35, 100 },
};
#define NSETS ((int)(sizeof(sets) / sizeof(sets[0])))

static void apply(JamesDSPLib *j, const Set *s)
{
	EchoDelaySetParam(j, s->in, s->time, s->smooth, s->offset, s->keep, s->model, s->stereo, s->fb, s->cutoff, s->res,
		s->ftype, s->srate, s->bits, s->mrate, s->mtime, s->mcut, s->diff, s->spread, s->dmode, s->dlevel, s->knee,
		s->sym, s->tone, s->wet, s->dry);
}

static int sameState(void)
{
	EchoDelay tmp = A.echoDelay;
	tmp.bufL = B.echoDelay.bufL; tmp.bufR = B.echoDelay.bufR;
	if (memcmp(&tmp, &B.echoDelay, sizeof(tmp)) != 0) return 0;
	return memcmp(A.echoDelay.bufL, B.echoDelay.bufL, ECHO_BUFLEN * sizeof(float)) == 0 &&
	       memcmp(A.echoDelay.bufR, B.echoDelay.bufR, ECHO_BUFLEN * sizeof(float)) == 0;
}

static void timing(const float *srcL, const float *srcR, const Set *st)
{
	double best[2] = { 1e30, 1e30 };
	for (int which = 0; which < 2; which++)
		for (int pass = 0; pass < 7; pass++)
		{
			memset(&A, 0, sizeof(A));
			A.fs = 48000.0f;
			apply(&A, st);
			EchoDelayEnable(&A);
			memcpy(aL, srcL, sizeof(aL)); memcpy(aR, srcR, sizeof(aR));
			A.tmpBuffer[0] = aL; A.tmpBuffer[1] = aR;
			const double t0 = eqNowNs();
			if (which) EchoDelayProcess(&A, N); else refProcess(&A, N);
			const double ns = (eqNowNs() - t0) / N;
			if (ns < best[which]) best[which] = ns;
			EchoDelayDisable(&A);
		}
	printf("  %-20s %8.1f %8.1f\n", st->name, best[0], best[1]);
}

int main(void)
{
	static float sL[EQ_COUNT][N], sR[EQ_COUNT][N];
	static const size_t blocks[] = { 1024, 64, 333 };
	long runs = 0, bad = 0;
	printf("== echo: new loop against the old one, byte for byte ==\n\n");
	for (int s = 0; s < EQ_COUNT; s++)
		eqFill((EqSig)s, 48000.0, sL[s], sR[s], N);
	for (int s = 0; s < EQ_COUNT; s++)
	for (int st = 0; st < NSETS; st++)
	{
		memset(&A, 0, sizeof(A)); memset(&B, 0, sizeof(B));
		A.fs = B.fs = 48000.0f;
		apply(&A, &sets[st]); apply(&B, &sets[st]);
		EchoDelayEnable(&A); EchoDelayEnable(&B);
		memcpy(aL, sL[s], sizeof(aL)); memcpy(aR, sR[s], sizeof(aR));
		memcpy(bL, sL[s], sizeof(bL)); memcpy(bR, sR[s], sizeof(bR));
		const size_t blk = blocks[(size_t)(s + st) % 3];
		int ok = 1;
		for (size_t off = 0; off < N; off += blk)
		{
			const size_t m = N - off < blk ? N - off : blk;
			if (off <= N / 2 && off + blk > N / 2)
			{
				/* Same change of settings for both, part way through. */
				apply(&A, &sets[(st + 3) % NSETS]); apply(&B, &sets[(st + 3) % NSETS]);
			}
			A.tmpBuffer[0] = aL + off; A.tmpBuffer[1] = aR + off;
			B.tmpBuffer[0] = bL + off; B.tmpBuffer[1] = bR + off;
			EchoDelayProcess(&A, m);
			refProcess(&B, m);
		}
		ok = eqSameBytes("left", aL, bL, N) & eqSameBytes("right", aR, bR, N);
		if (!sameState()) { printf("    DIFFERENT state\n"); ok = 0; }
		EchoDelayDisable(&A); EchoDelayDisable(&B);
		runs++;
		if (!ok)
		{
			bad++;
			printf("  FAIL  %s, then %s, %s\n", sets[st].name, sets[(st + 3) % NSETS].name, eqSigName[s]);
		}
	}
	printf("%ld runs of %d stereo samples, %ld off\n", runs, N, bad);

	/* Settings dragged between blocks, rate zero, depth set, phase frozen off
	   zero: run a moving LFO for a quarter of the signal, then stop it and turn
	   the cutoff and resonance knobs every block. */
	{
		static const Set start = { "drag start", 100, 300, 20, 0, 0, 1, 60, 50, 3000, 20, 0, 100, 24, 6.7f, 30, 80, 0, 0, 1, 0, 50, 0, 0, 35, 100 };
		static const int types[] = { 0, 2, 1 };
		static const size_t dblocks[] = { 64, 100, 480 };
		long dragRuns = 0, dragBad = 0;
		for (int s = 0; s < EQ_COUNT; s++)
		for (int ty = 0; ty < 3; ty++)
		for (int bi = 0; bi < 3; bi++)
		{
			const size_t blk = dblocks[bi];
			memset(&A, 0, sizeof(A)); memset(&B, 0, sizeof(B));
			A.fs = B.fs = 48000.0f;
			apply(&A, &start); apply(&B, &start);
			EchoDelayEnable(&A); EchoDelayEnable(&B);
			memcpy(aL, sL[s], sizeof(aL)); memcpy(aR, sR[s], sizeof(aR));
			memcpy(bL, sL[s], sizeof(bL)); memcpy(bR, sR[s], sizeof(bR));
			int blockNo = 0, frozen = 0;
			for (size_t off = 0; off < N; off += blk, blockNo++)
			{
				const size_t m = N - off < blk ? N - off : blk;
				if (off >= N / 4)
				{
					Set d = start;
					d.mrate = 0.0f; d.mcut = 100.0f; d.mtime = 40.0f; d.ftype = types[ty];
					d.cutoff = 400.0f * powf(2.0f, (float)(blockNo % 40) * 0.17f);
					d.res = (float)((blockNo * 7) % 60);
					apply(&A, &d); apply(&B, &d);
					if (!frozen)
					{
						frozen = 1;
						if (fabsf(sinf(A.echoDelay.modPhase)) < 0.3f)
							printf("    note: frozen phase %.3f is near zero\n", A.echoDelay.modPhase);
					}
				}
				A.tmpBuffer[0] = aL + off; A.tmpBuffer[1] = aR + off;
				B.tmpBuffer[0] = bL + off; B.tmpBuffer[1] = bR + off;
				EchoDelayProcess(&A, m);
				refProcess(&B, m);
			}
			int ok = eqSameBytes("left", aL, bL, N) & eqSameBytes("right", aR, bR, N);
			if (!sameState()) { printf("    DIFFERENT state\n"); ok = 0; }
			EchoDelayDisable(&A); EchoDelayDisable(&B);
			dragRuns++;
			if (!ok)
			{
				dragBad++;
				printf("  FAIL  drag, filter type %d, block %zu, %s\n", types[ty], blk, eqSigName[s]);
			}
		}
		printf("%ld drag runs, %ld off\n", dragRuns, dragBad);
		bad += dragBad;
	}

	/* The lock: one take and one give per SetParam, never left held. */
	{
		memset(&A, 0, sizeof(A));
		A.fs = 48000.0f;
		lockCalls = unlockCalls = lockDepth = lockMaxDepth = 0;
		apply(&A, &sets[0]);
		const int good = lockCalls == 1 && unlockCalls == 1 && lockDepth == 0 && lockMaxDepth == 1;
		printf("EchoDelaySetParam takes the lock once: %d take, %d give  %s\n", lockCalls, unlockCalls, good ? "ok" : "*** WRONG ***");
		if (!good) bad++;
	}

	printf("\ncost, music-like, best of 7 passes (ns per stereo sample, this PC)\n");
	printf("  %-20s %8s %8s\n", "setting", "old", "new");
	for (int st = 0; st < NSETS; st++)
		timing(sL[EQ_MUSIC], sR[EQ_MUSIC], &sets[st]);
	failures = bad != 0;
	printf("\n%s (%d failure%s)\n", failures ? "FAILED" : "PASSED", failures, failures == 1 ? "" : "s");
	return failures ? 1 : 0;
}
