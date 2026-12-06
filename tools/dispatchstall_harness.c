// Does a long rebuild on the settings thread hold up blocks that do not use it?
//
//   NDK=$LOCALAPPDATA/Android/Sdk/ndk/<ver>/toolchains/llvm/prebuilt/windows-x86_64/bin
//   J=app/src/main/cpp/libjamesdsp/Main/libjamesdsp/jni/jamesdsp/jdsp
//   $NDK/x86_64-linux-android29-clang -O2 -w -ffp-contract=off -I $J tools/dispatchstall_harness.c \
//       <engine objects> -lm -llog -lpthread -o tools/dispatchstall_x86
//
// The settings thread takes the engine lock for long work (a new impulse
// response decoded and resampled, a minimum-phase filter generated, a rate
// change). The audio thread used to take that same lock for each of 28
// effects, switched on or not, plus twice more per block, so one rebuild of
// something unrelated froze every block until it was done. Now a switched-off
// effect, the chain order and an idle smooth volume are read without the lock.
//
// A holder thread takes the lock for 20 ms at a time, over and over, while
// blocks run as fast as they can; the time of each block is measured.
//   1. nothing switched on: blocks must not wait for the holder.
//   2. an effect switched on that really uses the lock: its blocks still have
//      to wait, or the lock would have been taken away from something it
//      protects.
//   3. the settings thread switches effects on and off as fast as it can while
//      blocks run: nothing non-finite may come out and nothing may crash.
// Timing is the only way to see this, so the limits are loose (10 ms against
// a 20 ms hold) and one slow block from the machine itself is forgiven.
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <math.h>
#include <time.h>
#include <unistd.h>
#include <pthread.h>
#include "jdsp_header.h"

// pitch shifting is not under test; keep the link free of Rubber Band
int RubberBandPrepare(PitchShift *p, float fs, int formant) { return 0; }
void RubberBandProcess(PitchShift *p, const float *const *in, float *const *out, int n) { }
void RubberBandRelease(PitchShift *p) { }

static int failures = 0;
#define CHECK(cond, ...) do { int ok_ = (cond); printf("%s ", ok_ ? "PASS" : "FAIL"); printf(__VA_ARGS__); printf("\n"); if (!ok_) failures++; } while (0)

static double nowMs(void)
{
	struct timespec t;
	clock_gettime(CLOCK_MONOTONIC, &t);
	return t.tv_sec * 1e3 + t.tv_nsec / 1e6;
}

static JamesDSPLib *dsp;
static volatile int stopHolder, holderRounds;

static void *holder(void *a)
{
	(void)a;
	while (!stopHolder)
	{
		jdsp_lock(dsp);
		const double t0 = nowMs();
		while (nowMs() - t0 < 20.0)
			usleep(500);
		holderRounds++;
		jdsp_unlock(dsp);
		usleep(1500);
	}
	return 0;
}

static JamesDSPLib *fresh(void)
{
	JamesDSPLib *d = (JamesDSPLib *)calloc(1, sizeof(JamesDSPLib));
	JamesDSPInit(d, 128, 48000);
	return d;
}

// Runs blocks for ms milliseconds against the holder; returns the worst block.
static double runAgainstHolder(int ms, long *slow, long *blocks)
{
	static float in[256], out[256];
	for (int i = 0; i < 256; i++) in[i] = 0.2f * sinf(0.03f * i);
	// the first block of an engine has no copy of the chain order yet and waits
	// for the lock like it always did; it is not what is measured here
	dsp->processFloatMultiplexd(dsp, in, out, 128);
	stopHolder = 0; holderRounds = 0;
	pthread_t t;
	pthread_create(&t, 0, holder, 0);
	usleep(5000);
	double worst = 0;
	long s = 0, n = 0;
	const double end = nowMs() + ms;
	while (nowMs() < end)
	{
		const double t0 = nowMs();
		dsp->processFloatMultiplexd(dsp, in, out, 128);
		const double dt = nowMs() - t0;
		if (dt > worst) worst = dt;
		if (dt > 10.0) s++;
		n++;
		usleep(200);
	}
	stopHolder = 1;
	pthread_join(t, 0);
	*slow = s; *blocks = n;
	return worst;
}

static volatile int stopToggle;
static void *toggler(void *a)
{
	(void)a;
	long k = 0;
	while (!stopToggle)
	{
		switch (k++ % 6)
		{
		case 0: BalanceEnable(dsp); break;
		case 1: BalanceDisable(dsp); break;
		case 2: ImagingEnable(dsp); break;
		case 3: ImagingDisable(dsp); break;
		case 4: LowEndEnable(dsp); break;
		case 5: LowEndDisable(dsp); break;
		}
	}
	return (void *)k;
}

int main(void)
{
	JamesDSPGlobalMemoryAllocation();

	{
		dsp = fresh();
		long slow, blocks;
		double worst = runAgainstHolder(1200, &slow, &blocks);
		printf("TIME nothing on: %ld blocks, worst %.2f ms, %ld over 10 ms, holder took the lock %d times\n", blocks, worst, slow, holderRounds);
		CHECK(slow == 0, "nothing switched on: blocks do not wait for the lock holder (%ld of %ld over 10 ms)", slow, blocks);
		JamesDSPFree(dsp); free(dsp);
	}
	{
		dsp = fresh();
		BalanceEnable(dsp);
		long slow, blocks;
		double worst = runAgainstHolder(1200, &slow, &blocks);
		printf("TIME balance on: %ld blocks, worst %.2f ms, %ld over 10 ms, holder took the lock %d times\n", blocks, worst, slow, holderRounds);
		CHECK(slow >= 5, "an effect that uses the lock still waits for it (%ld blocks over 10 ms)", slow);
		JamesDSPFree(dsp); free(dsp);
	}
	{
		dsp = fresh();
		static float in[256], out[256];
		for (int i = 0; i < 256; i++) in[i] = 0.2f * sinf(0.03f * i);
		stopToggle = 0;
		pthread_t t;
		pthread_create(&t, 0, toggler, 0);
		long bad = 0, blocks = 0;
		const double end = nowMs() + 1500;
		while (nowMs() < end)
		{
			dsp->processFloatMultiplexd(dsp, in, out, 128);
			for (int i = 0; i < 256; i++) if (!isfinite(out[i])) bad++;
			blocks++;
		}
		stopToggle = 1;
		void *flips;
		pthread_join(t, &flips);
		CHECK(bad == 0, "effects switched on and off %ld times during %ld blocks: %ld non-finite samples", (long)flips, blocks, bad);
		JamesDSPFree(dsp); free(dsp);
	}
	printf(failures ? "FAIL (%d)\n" : "PASS\n", failures);
	return failures != 0;
}
