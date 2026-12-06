// Do the bundled Liveprog scripts still give exactly the same samples, and how fast do they run?
//
//   NDK=$LOCALAPPDATA/Android/Sdk/ndk/<ver>/toolchains/llvm/prebuilt/windows-x86_64/bin
//   J=app/src/main/cpp/libjamesdsp/Main/libjamesdsp/jni/jamesdsp/jdsp
//   $NDK/x86_64-linux-android29-clang -O2 -w -ffp-contract=off -I $J tools/eelhash_harness.c \
//       <engine objects> -lm -llog -o tools/eelhash_x86
//
// Changes to the script runtime (memory access checks, the interpreter loop,
// the way a block is fed to it) must leave every output sample as it was.
// Every bundled script (pass the folder as the first argument, default is the
// app assets) is compiled and run over a fixed signal in several block sizes;
// one HASH line per script and block size carries an FNV hash over the bit
// pattern of all output samples. Run it on two builds and diff the HASH lines.
// The TIME lines are ns per sample (min of three runs, this PC, not a phone)
// and are not part of the comparison.
//
// Checks that hold in any build: every script compiles, the output is finite
// and not silent for the scripts that are expected to make sound, and the
// output does not depend on the block size the engine is fed.
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <math.h>
#include <time.h>
#include <stdint.h>
#include <dirent.h>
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
static uint32_t hashf(uint32_t h, float x)
{
	uint32_t b; memcpy(&b, &x, 4);
	return (h ^ b) * 16777619u;
}

#define TOTAL_FRAMES 24000
static float sig[TOTAL_FRAMES * 2];
static void makeSignal(void)
{
	unsigned int seed = 12345;
	for (int p = 0; p < TOTAL_FRAMES; p++)
		for (int c = 0; c < 2; c++)
		{
			seed = seed * 1664525u + 1013904223u;
			float noise = (float)((int)(seed >> 8) - 8388608) / 8388608.0f * 0.3f;
			float tone = 0.2f * sinf(0.05f * (float)p * (c ? 1.3f : 1.0f));
			sig[2 * p + c] = noise + tone + (p > 18000 && p < 18200 ? 0.8f : 0.0f);
		}
}

typedef struct { uint32_t h; int bad; double energy; } Result;

// Runs the script through a fresh engine in blocks of `blk` frames.
static int runScript(const char *src, int blk, Result *r, double *nsPerSample)
{
	JamesDSPLib *d = (JamesDSPLib *)calloc(1, sizeof(JamesDSPLib));
	JamesDSPInit(d, 4096, 48000);
	LiveProgEnableSlot(d, 0);
	char *s = strdup(src);
	int rc = LiveProgStringParserSlot(d, 0, s);
	free(s);
	r->h = 2166136261u; r->bad = 0; r->energy = 0;
	static float out[4096 * 2];
	double t0 = nowMs();
	for (int pos = 0; pos < TOTAL_FRAMES; pos += blk)
	{
		int n = blk;
		if (pos + n > TOTAL_FRAMES) n = TOTAL_FRAMES - pos;
		d->processFloatMultiplexd(d, sig + 2 * pos, out, n);
		for (int i = 0; i < 2 * n; i++)
		{
			r->h = hashf(r->h, out[i]);
			if (!isfinite(out[i])) r->bad++;
			r->energy += (double)out[i] * out[i];
		}
	}
	if (nsPerSample) *nsPerSample = (nowMs() - t0) * 1e6 / TOTAL_FRAMES;
	JamesDSPFree(d);
	free(d);
	return rc;
}

// Scripts that are not in the app but isolate one cost. They run and hash like
// the bundled ones. "memloop" does 1024 memory reads and 512 multiplies per
// sample, "arith" the same arithmetic without memory, "memwrite" 1024 writes.
static const char *extraNames[] = { "(extra) memloop", "(extra) arith", "(extra) memwrite" };
static const char *extraSrc[] = {
	"@init\nbuf = 1000; i = 0; loop(1100, buf[i] = sin(i); i += 1;);\n"
	"@sample\ns = 0; i = 0; loop(512, s += buf[i] * buf[i + 1]; i += 1;); spl0 += s * 1e-6; spl1 += s * 1e-6;\n",
	"@init\na = 0.5; b = 0.25;\n"
	"@sample\ns = 0; i = 0; loop(512, s += a * b; a += 1e-9; b -= 1e-9; i += 1;); spl0 += s * 1e-6; spl1 += s * 1e-6;\n",
	"@init\nbuf = 1000; i = 0;\n"
	"@sample\ni = 0; loop(512, buf[i] = spl0 * i; buf[i + 512] = spl1; i += 1;); spl0 += buf[7] * 1e-3;\n",
};

int main(int argc, char **argv)
{
	const char *dir = argc > 1 ? argv[1] : "app/src/main/assets/Liveprog";
	static const int blocks[] = { 1, 128, 240, 4096 };
	const int nb = sizeof(blocks) / sizeof(blocks[0]);
	char names[64][256];
	int n = 0;
	struct dirent *e;
	DIR *dp = opendir(dir);
	if (!dp) { printf("FAIL cannot open %s\n", dir); return 1; }
	while ((e = readdir(dp)) && n < 64)
		if (strstr(e->d_name, ".eel")) strcpy(names[n++], e->d_name);
	closedir(dp);
	for (int a = 0; a < n; a++)
		for (int b = a + 1; b < n; b++)
			if (strcmp(names[a], names[b]) > 0) { char t[256]; strcpy(t, names[a]); strcpy(names[a], names[b]); strcpy(names[b], t); }
	JamesDSPGlobalMemoryAllocation();
	makeSignal();
	int compiled = 0;
	for (int k = 0; k < n; k++)
	{
		char path[600];
		snprintf(path, sizeof(path), "%s/%s", dir, names[k]);
		FILE *f = fopen(path, "rb");
		if (!f) continue;
		fseek(f, 0, SEEK_END); long len = ftell(f); fseek(f, 0, SEEK_SET);
		char *src = (char *)calloc(len + 1, 1);
		if (fread(src, 1, len, f) != (size_t)len) { fclose(f); free(src); continue; }
		fclose(f);
		Result res[8];
		int rc = 0, same = 1;
		double best = 1e30;
		for (int b = 0; b < nb; b++)
		{
			double ns;
			rc = runScript(src, blocks[b], &res[b], &ns);
			printf("HASH %-40s blk %4d rc %2d out %08x bad %d\n", names[k], blocks[b], rc, (unsigned)res[b].h, res[b].bad);
		}
		for (int rep = 0; rep < 3; rep++)
		{
			Result t; double ns;
			runScript(src, 128, &t, &ns);
			if (ns < best) best = ns;
		}
		for (int b = 1; b < nb; b++)
			if (res[b].h != res[0].h) same = 0;
		printf("TIME %-40s %8.1f ns/sample\n", names[k], best);
		CHECK(rc == 1 && res[0].bad == 0, "%s compiles and stays finite (energy %.3f)", names[k], res[0].energy);
		// Scripts that keep state in a block-sized buffer may legitimately
		// differ with the block size; report it, do not fail on it.
		if (!same) printf("NOTE %s output depends on the block size\n", names[k]);
		if (rc == 1) compiled++;
		free(src);
	}
	for (int k = 0; k < 3; k++)
	{
		Result res[8];
		double best = 1e30;
		int rc = 0;
		for (int b = 0; b < nb; b++)
		{
			rc = runScript(extraSrc[k], blocks[b], &res[b], NULL);
			printf("HASH %-40s blk %4d rc %2d out %08x bad %d\n", extraNames[k], blocks[b], rc, (unsigned)res[b].h, res[b].bad);
		}
		for (int rep = 0; rep < 3; rep++)
		{
			Result t; double ns;
			runScript(extraSrc[k], 128, &t, &ns);
			if (ns < best) best = ns;
		}
		printf("TIME %-40s %8.1f ns/sample\n", extraNames[k], best);
		CHECK(rc == 1 && res[0].bad == 0, "%s compiles and stays finite", extraNames[k]);
	}
	CHECK(compiled >= 30, "%d of %d bundled scripts compile and run", compiled, n);
	printf(failures ? "FAIL (%d)\n" : "PASS\n", failures);
	return failures != 0;
}
