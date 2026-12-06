// Does a Liveprog reload still start from all-zero memory, and what does it cost?
//
//   NDK=$LOCALAPPDATA/Android/Sdk/ndk/<ver>/toolchains/llvm/prebuilt/windows-x86_64/bin
//   J=app/src/main/cpp/libjamesdsp/Main/libjamesdsp/jni/jamesdsp/jdsp
//   $NDK/x86_64-linux-android29-clang -O2 -w -ffp-contract=off -I $J tools/lpram_harness.c \
//       <engine objects> -lm -llog -o tools/lpram_x86
//
// Every Liveprog slot owns a 64 MiB script memory (16M floats). Compiling a
// script used to write zeros over all of it, which touches every page: each
// slot that was ever compiled then costs 64 MiB of resident memory, and the
// writes run under the engine lock. The reset now hands the pages back to the
// kernel instead, so nothing is touched, and scripts must still find every
// float zero, since many of them (delay lines, buffers) rely on that.
//
// Checks: (1) after a script has dirtied memory low, in the middle and at the
// very top, a reload into the same slot reads zero all over the 64 MiB, for
// each of the four slots; (2) compiling into all four slots leaves resident
// memory nearly where it was; (3) the bundled scripts compile and give the
// same output as before (the SCRIPT lines are for comparing two builds;
// pass the scripts folder as the first argument, default is the app assets).
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <math.h>
#include <time.h>
#include <dirent.h>
#include "jdsp_header.h"

// pitch shifting is not under test; keep the link free of Rubber Band
int RubberBandPrepare(PitchShift *p, float fs, int formant) { return 0; }
void RubberBandProcess(PitchShift *p, const float *const *in, float *const *out, int n) { }
void RubberBandRelease(PitchShift *p) { }

static int failures = 0;
#define CHECK(cond, ...) do { int ok_ = (cond); printf("%s ", ok_ ? "PASS" : "FAIL"); printf(__VA_ARGS__); printf("\n"); if (!ok_) failures++; } while (0)

static long rssKb(void)
{
	FILE *f = fopen("/proc/self/status", "r");
	char line[256];
	long kb = -1;
	if (!f) return -1;
	while (fgets(line, sizeof(line), f))
		if (!strncmp(line, "VmRSS:", 6)) { kb = atol(line + 6); break; }
	fclose(f);
	return kb;
}
static double nowMs(void)
{
	struct timespec t;
	clock_gettime(CLOCK_MONOTONIC, &t);
	return t.tv_sec * 1e3 + t.tv_nsec / 1e6;
}

static JamesDSPLib *newEngine(void)
{
	JamesDSPLib *d = (JamesDSPLib *)calloc(1, sizeof(JamesDSPLib));
	JamesDSPInit(d, 128, 48000);
	return d;
}

static int load(JamesDSPLib *d, int slot, const char *src)
{
	char *s = strdup(src);
	int rc = LiveProgStringParserSlot(d, slot, s);
	free(s);
	return rc;
}

static float run1(JamesDSPLib *d, float *last)
{
	float in[256], out[256];
	for (int i = 0; i < 128; i++) { in[2 * i] = 0.25f; in[2 * i + 1] = 0.25f; }
	d->processFloatMultiplexd(d, in, out, 128);
	*last = out[254];
	return out[0];
}

// What a script finds in memory after another one dirtied it.
static const char *dirty =
	"@init\n"
	"i = 0; loop(100000, i[0] = 1; i += 1;);\n"
	"p = 1048576; p[0] = 5; p[100] = 5;\n"
	"m = 8388608; m[0] = 3; m[4095] = 3; m[4096] = 3;\n"
	"q = 16777215; q[0] = 9;\n"
	"t = 16777000; t[0] = 7; t[100] = 7;\n"
	"@sample\n"
	"spl0 = spl0;\n";
static const char *scan =
	"@init\n"
	"s = 0; base = 0;\n"
	"loop(16, i = base; loop(1048576, s += abs(i[0]); i += 1;); base += 1048576;);\n"
	"@sample\n"
	"spl0 = s; spl1 = s;\n";

static uint32_t hashf(uint32_t h, float x)
{
	uint32_t b; memcpy(&b, &x, 4);
	return (h ^ b) * 16777619u;
}

int main(int argc, char **argv)
{
	JamesDSPGlobalMemoryAllocation();

	printf("== zero memory after a reload ==\n");
	{
		JamesDSPLib *d = newEngine();
		for (int slot = 0; slot <= JDSP_LIVEPROG_EXTRA; slot++)
		{
			float last, o;
			LiveProgEnableSlot(d, slot);
			int rc1 = load(d, slot, dirty);
			run1(d, &last);
			int rc2 = load(d, slot, scan);
			o = run1(d, &last);
			CHECK(rc1 == 1 && rc2 == 1 && o == 0.0f && last == 0.0f,
				"slot %d: reload reads 0 over all 16M floats (rc %d/%d, sum seen %g)", slot, rc1, rc2, o);
			LiveProgDisableSlot(d, slot);
		}
		// compile again over a script that has just run, a few times
		float last, o = 1;
		LiveProgEnableSlot(d, 0);
		for (int r = 0; r < 3; r++) { load(d, 0, dirty); run1(d, &last); load(d, 0, scan); o = run1(d, &last); }
		CHECK(o == 0.0f, "slot 0 again after three more dirty/scan rounds: sum seen %g", o);
	}

	printf("== resident memory and time of a compile ==\n");
	{
		JamesDSPLib *d = newEngine();
		const char *tiny = "@init\nx = 1;\np = 1000; p[0] = 2;\n@sample\nspl0 = spl0 * x;\n";
		long r0 = rssKb();
		double best = 1e9, worst = 0;
		for (int round = 0; round < 5; round++)
			for (int slot = 0; slot <= JDSP_LIVEPROG_EXTRA; slot++)
			{
				double t0 = nowMs();
				load(d, slot, tiny);
				double dt = nowMs() - t0;
				if (dt < best) best = dt;
				if (dt > worst) worst = dt;
			}
		long r1 = rssKb();
		printf("TIME compile of a tiny script: best %.3f ms, worst %.3f ms (20 compiles, 4 slots)\n", best, worst);
		printf("RSS before %ld KiB, after compiling every slot five times %ld KiB, grew %ld KiB\n", r0, r1, r1 - r0);
		CHECK(r1 - r0 < 16 * 1024, "four compiled slots add less than 16 MiB resident (added %ld KiB)", r1 - r0);
	}

	printf("== bundled scripts ==\n");
	{
		const char *dir = argc > 1 ? argv[1] : "app/src/main/assets/Liveprog";
		DIR *dp = opendir(dir);
		char names[64][256];
		int n = 0;
		struct dirent *e;
		if (!dp) { printf("FAIL cannot open %s\n", dir); return 1; }
		while ((e = readdir(dp)) && n < 64)
			if (strstr(e->d_name, ".eel")) strcpy(names[n++], e->d_name);
		closedir(dp);
		for (int a = 0; a < n; a++)
			for (int b = a + 1; b < n; b++)
				if (strcmp(names[a], names[b]) > 0) { char t[256]; strcpy(t, names[a]); strcpy(names[a], names[b]); strcpy(names[b], t); }
		int compiled = 0;
		JamesDSPLib *d = newEngine();
		LiveProgEnableSlot(d, 0);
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
			int rc = LiveProgStringParserSlot(d, 0, src);
			free(src);
			uint32_t h = 2166136261u;
			unsigned int seed = 12345;
			float in[256], out[256];
			for (int blk = 0; blk < 200; blk++)
			{
				for (int i = 0; i < 256; i++)
				{
					seed = seed * 1664525u + 1013904223u;
					in[i] = (float)((int)(seed >> 8) - 8388608) / 8388608.0f * 0.3f + 0.2f * sinf(0.05f * (float)(blk * 128 + i / 2));
				}
				d->processFloatMultiplexd(d, in, out, 128);
				for (int i = 0; i < 256; i++) h = hashf(h, out[i]);
			}
			printf("SCRIPT %-40s rc %2d out %08x\n", names[k], rc, (unsigned)h);
			if (rc == 1) compiled++;
		}
		CHECK(compiled >= 30, "%d of %d bundled scripts compile and run", compiled, n);
	}
	printf(failures ? "FAIL (%d)\n" : "PASS\n", failures);
	return failures != 0;
}
