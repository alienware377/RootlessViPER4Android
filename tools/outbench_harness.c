// What does the always-on part of the engine cost per frame with every effect off?
//
//   NDK=$LOCALAPPDATA/Android/Sdk/ndk/<ver>/toolchains/llvm/prebuilt/windows-x86_64/bin
//   J=app/src/main/cpp/libjamesdsp/Main/libjamesdsp/jni/jamesdsp/jdsp
//   $NDK/x86_64-linux-android29-clang -O2 -w -ffp-contract=off -I $J tools/outbench_harness.c \
//       <engine objects> -lm -llog -o tools/outbench_x86
//
// Times a whole block (sample conversion, the effect dispatch, the output stage
// with each limiter mode, the finite checks) through processFloatMultiplexd and
// prints nanoseconds per frame, best of several runs. Never fails; the numbers
// are for comparing two builds on the same machine (x86, not a phone).
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <math.h>
#include <time.h>
#include "jdsp_header.h"

// pitch shifting is not under test; keep the link free of Rubber Band
int RubberBandPrepare(PitchShift *p, float fs, int formant) { return 0; }
void RubberBandProcess(PitchShift *p, const float *const *in, float *const *out, int n) { }
void RubberBandRelease(PitchShift *p) { }

static double nowNs(void)
{
	struct timespec t;
	clock_gettime(CLOCK_MONOTONIC, &t);
	return t.tv_sec * 1e9 + t.tv_nsec;
}

int main(void)
{
	JamesDSPGlobalMemoryAllocation();
	static float in[2 * 1024], out[2 * 1024];
	unsigned rs = 99;
	for (int i = 0; i < 2048; i++)
	{
		rs = rs * 1664525u + 1013904223u;
		in[i] = 0.9f * ((float)((rs >> 9) & 0xFFFF) / 32768.0f - 1.0f);
	}
	const char *names[] = {"peak limiter", "soft saturator", "limiter off", "ViPER classic"};
	for (int rate = 0; rate < 2; rate++)
	{
		const float fs = rate ? 44100.0f : 96000.0f;
		for (int mode = 0; mode < 4; mode++)
		{
			JamesDSPLib *j = (JamesDSPLib *)calloc(1, sizeof(JamesDSPLib));
			JamesDSPInit(j, 1024, fs);
			JLimiterSetMode(j, mode);
			for (int w = 0; w < 50; w++) j->processFloatMultiplexd(j, in, out, 1024);
			double best = 1e30;
			for (int run = 0; run < 15; run++)
			{
				const double t0 = nowNs();
				for (int b = 0; b < 400; b++) j->processFloatMultiplexd(j, in, out, 1024);
				const double dt = (nowNs() - t0) / (400.0 * 1024.0);
				if (dt < best) best = dt;
			}
			printf("TIME %s%s: %.2f ns per frame\n", names[mode], rate ? "" : " (96 kHz, resampled)", best);
			JamesDSPFree(j);
			free(j);
		}
	}
	return 0;
}
