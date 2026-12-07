// Does the impulse response loader give back everything it takes?
//
//   NDK=$LOCALAPPDATA/Android/Sdk/ndk/<ver>/toolchains/llvm/prebuilt/windows-x86_64/bin
//   J=app/src/main/cpp/libjamesdsp/Main/libjamesdsp/jni/jamesdsp/jdsp
//   $NDK/x86_64-linux-android29-clang -O0 -w -ffp-contract=off -I $J \
//       -Wl,--allow-multiple-definition -Wl,--wrap=malloc -Wl,--wrap=calloc -Wl,--wrap=realloc -Wl,--wrap=free \
//       tools/irleak_harness.c app/src/main/cpp/libjdspimptoolbox/libsamplerate/samplerate.c app/src/main/cpp/libjdspimptoolbox/libsamplerate/src_linear.c \
//       app/src/main/cpp/libjdspimptoolbox/libsamplerate/src_sinc.c <engine objects> -lm -llog -o tools/irleak_x86
//
// (The loader ships as its own library and repeats a few small helpers the
// engine has too, hence the multiple-definition flag; the loader's own win.
// -O0 on purpose: at -O2 the compiler drops the stray store of the mono
// minimum-phase case as dead, and the guard bytes then have nothing to catch.)
//
// Includes the loader source itself and drives ReadImpulseResponseToFloat
// (and OfflineAudioResample) with a stand-in JNIEnv that counts every string
// and array it hands out against every release. Heap blocks are counted
// through a malloc wrapper too, and each carries guard bytes in front, so a
// write just before a block (the mono minimum-phase run wrote one) is caught
// when the block is freed. The loader is called with good and bad input many
// times; nothing may stay outstanding afterwards.
//
// The curve helpers of the EQ and compander cards (ComputeEqResponse and
// friends) get the same treatment: every double or float array they borrow
// must come back, and with IR_DUMP set their results are checksummed too.
//
// With IR_DUMP set it also prints a checksum of every result, so a build of
// the old loader and one of the new can be compared line by line.
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <math.h>
#include <stdint.h>
#include <unistd.h>
#include <sys/stat.h>
#ifndef IR_SRC
#define IR_SRC "../app/src/main/cpp/libjdspimptoolbox/main/JdspImpResToolbox.c"
#endif

// ---- heap accounting -------------------------------------------------------
#define PAD 64
static long liveBlocks = 0, liveBytes = 0, guardHits = 0;
void *__real_malloc(size_t n);
void *__real_calloc(size_t a, size_t b);
void *__real_realloc(void *p, size_t n);
void __real_free(void *p);
static const uint64_t MAGIC = 0x5a17c0de5a17c0deULL;
static void *tag(unsigned char *p, size_t n)
{
	if (!p) return 0;
	memcpy(p, &n, sizeof(n));
	memcpy(p + 8, &MAGIC, 8);
	memset(p + 16, 0xA5, PAD - 16);
	liveBlocks++; liveBytes += (long)n;
	return p + PAD;
}
void *__wrap_malloc(size_t n) { return tag((unsigned char *)__real_malloc(n + PAD), n); }
void *__wrap_calloc(size_t a, size_t b)
{
	size_t n = a * b;
	unsigned char *p = (unsigned char *)__real_malloc(n + PAD);
	if (p) memset(p + PAD, 0, n);
	return tag(p, n);
}
static int ours(unsigned char *p)
{
	uint64_t m;
	memcpy(&m, p - PAD + 8, 8);
	return m == MAGIC;
}
void __wrap_free(void *q)
{
	if (!q) return;
	unsigned char *p = (unsigned char *)q;
	if (!ours(p)) { __real_free(q); return; }
	unsigned char *h = p - PAD;
	for (int i = 16; i < PAD; i++)
		if (h[i] != 0xA5) { guardHits++; break; }
	size_t n; memcpy(&n, h, sizeof(n));
	liveBlocks--; liveBytes -= (long)n;
	memset(h + 8, 0, 8);
	__real_free(h);
}
void *__wrap_realloc(void *q, size_t n)
{
	if (!q) return __wrap_malloc(n);
	unsigned char *p = (unsigned char *)q;
	if (!ours(p)) return __real_realloc(q, n);
	size_t old; memcpy(&old, p - PAD, sizeof(old));
	void *r = __wrap_malloc(n);
	if (r) memcpy(r, q, old < n ? old : n);
	__wrap_free(q);
	return r;
}

#include IR_SRC

// A JDK's jni.h (the host runs) names the function table with a trailing
// underscore; the NDK's does not.
#ifdef _JAVASOFT_JNI_H_
#define JNINativeInterface JNINativeInterface_
#endif

// ---- stand-in JNIEnv -------------------------------------------------------
typedef struct { int len; void *data; } Arr;
static int strOut = 0, intOut = 0, dblOut = 0, fltOut = 0;
static const char *getUtf(JNIEnv *e, jstring s, jboolean *c)
{
	size_t n = strlen((const char *)s) + 1;
	char *p = malloc(n); memcpy(p, (const char *)s, n); strOut++; return p;
}
static void relUtf(JNIEnv *e, jstring s, const char *p) { strOut--; free((void *)p); }
static jstring newUtf(JNIEnv *e, const char *s) { size_t n = strlen(s) + 1; char *p = malloc(n); memcpy(p, s, n); return (jstring)p; }
static jsize getLen(JNIEnv *e, jarray a) { return ((Arr *)a)->len; }
static jint *getInts(JNIEnv *e, jintArray a, jboolean *c)
{
	Arr *x = (Arr *)a;
	jint *p = malloc(x->len * sizeof(jint) + 1);
	memcpy(p, x->data, x->len * sizeof(jint));
	intOut++; return p;
}
static void relInts(JNIEnv *e, jintArray a, jint *p, jint mode)
{
	Arr *x = (Arr *)a;
	if (mode != 2) memcpy(x->data, p, x->len * sizeof(jint));
	free(p); intOut--;
}
static void setInts(JNIEnv *e, jintArray a, jsize s, jsize n, const jint *b) { memmove((jint *)((Arr *)a)->data + s, b, n * sizeof(jint)); }
static jfloatArray newFloats(JNIEnv *e, jsize n)
{
	Arr *a = malloc(sizeof(Arr)); a->len = n; a->data = calloc(n ? n : 1, sizeof(float));
	return (jfloatArray)a;
}
static void setFloats(JNIEnv *e, jfloatArray a, jsize s, jsize n, const jfloat *b) { memcpy((float *)((Arr *)a)->data + s, b, n * sizeof(float)); }
static jdouble *getDbls(JNIEnv *e, jdoubleArray a, jboolean *c)
{
	Arr *x = (Arr *)a;
	jdouble *p = malloc(x->len * sizeof(jdouble) + 1);
	memcpy(p, x->data, x->len * sizeof(jdouble));
	dblOut++; return p;
}
static void relDbls(JNIEnv *e, jdoubleArray a, jdouble *p, jint mode)
{
	Arr *x = (Arr *)a;
	if (mode != 2) memcpy(x->data, p, x->len * sizeof(jdouble));
	free(p); dblOut--;
}
static jfloat *getFlts(JNIEnv *e, jfloatArray a, jboolean *c)
{
	Arr *x = (Arr *)a;
	jfloat *p = malloc(x->len * sizeof(jfloat) + 1);
	memcpy(p, x->data, x->len * sizeof(jfloat));
	fltOut++; return p;
}
static void relFlts(JNIEnv *e, jfloatArray a, jfloat *p, jint mode)
{
	Arr *x = (Arr *)a;
	if (mode != 2) memcpy(x->data, p, x->len * sizeof(jfloat));
	free(p); fltOut--;
}
static void setDbls(JNIEnv *e, jdoubleArray a, jsize s, jsize n, const jdouble *b) { memcpy((double *)((Arr *)a)->data + s, b, n * sizeof(double)); }
static void freeFloats(jfloatArray a) { if (a) { free(((Arr *)a)->data); free(a); } }

static void writeWav(const char *path, const float *x, int frames, int ch, int fs)
{
	FILE *f = fopen(path, "wb");
	int data = frames * ch * 4, v;
	short s;
	fwrite("RIFF", 1, 4, f); v = 36 + data; fwrite(&v, 4, 1, f);
	fwrite("WAVEfmt ", 1, 8, f); v = 16; fwrite(&v, 4, 1, f);
	s = 3; fwrite(&s, 2, 1, f); s = ch; fwrite(&s, 2, 1, f);
	fwrite(&fs, 4, 1, f); v = fs * ch * 4; fwrite(&v, 4, 1, f);
	s = ch * 4; fwrite(&s, 2, 1, f); s = 32; fwrite(&s, 2, 1, f);
	fwrite("data", 1, 4, f); fwrite(&data, 4, 1, f);
	fwrite(x, 4, frames * ch, f);
	fclose(f);
}

static JNIEnv env;
static int fails = 0, dump = 0;
#define CHECK(cond, ...) do { int ok_ = (cond); printf("%s ", ok_ ? "PASS" : "FAIL"); printf(__VA_ARGS__); printf("\n"); if (!ok_) fails++; } while (0)

static uint32_t sum(const float *x, int n)
{
	uint32_t h = 2166136261u;
	for (int i = 0; i < n; i++) { uint32_t b; memcpy(&b, &x[i], 4); h = (h ^ b) * 16777619u; }
	return h;
}

// One call. adv may have any size; returns the result array (or 0).
static jfloatArray call(const char *path, int mode, int *adv, int advLen, int info[4])
{
	Arr ai = {4, info}, aa = {advLen, adv};
	return Java_me_timschneeberger_rootlessjamesdsp_interop_JdspImpResToolbox_ReadImpulseResponseToFloat(
			&env, 0, (jstring)path, 48000, (jintArray)&ai, mode, (jintArray)&aa);
}

// Runs one case many times and checks nothing stays outstanding.
static void leakCase(const char *label, const char *path, int mode, int advLen, int expectNull)
{
	long b0, y0, g0 = guardHits;
	int rounds = 40;
	int s0 = strOut, i0 = intOut;
	// The C library keeps a few blocks of its own (thread stacks, stdio) that
	// come and go on their own, so a handful either way is not a leak; a leak
	// per call shows as dozens over the runs.
	for (int r = -1; r < rounds; r++)
	{
		if (r == 0) { b0 = liveBlocks; y0 = liveBytes; }
		// Room for the longest list a case passes (7), not just the valid 6
		int adv[8] = {-80, -100, 0, 0, 0, 0, 0, 0};
		int info[4] = {0};
		jfloatArray out = call(path, mode, adv, advLen, info);
		if (r == 0 && dump && out)
			printf("SUM %s mode %d ch %d frames %d crc %08x data %08x\n", label, mode, info[0], info[1], (unsigned)info[2],
				sum((float *)((Arr *)out)->data, ((Arr *)out)->len));
		if (expectNull != -1 && (out == 0) != expectNull)
		{ CHECK(0, "%s: result %s", label, out ? "not null" : "null"); expectNull = -1; }
		freeFloats(out);
	}
	CHECK(labs(liveBlocks - b0) <= 3 && strOut == s0 && intOut == i0 && guardHits == g0,
		"%s (mode %d): %d runs left %ld blocks (%ld bytes), %d strings, %d arrays unreleased, %ld guard hits",
		label, mode, rounds + 1, liveBlocks - b0, liveBytes - y0, strOut - s0, intOut - i0, guardHits - g0);
}

int main(int argc, char **argv)
{
	dump = getenv("IR_DUMP") != 0;
	mkdir("/tmp/irleak", 0777);
	if (chdir("/tmp/irleak")) return 2;
	struct JNINativeInterface fn;
	memset(&fn, 0, sizeof(fn));
	fn.GetStringUTFChars = getUtf;
	fn.ReleaseStringUTFChars = relUtf;
	fn.NewStringUTF = newUtf;
	fn.GetArrayLength = getLen;
	fn.GetIntArrayElements = getInts;
	fn.ReleaseIntArrayElements = relInts;
	fn.SetIntArrayRegion = setInts;
	fn.NewFloatArray = newFloats;
	fn.SetFloatArrayRegion = setFloats;
	fn.GetDoubleArrayElements = getDbls;
	fn.ReleaseDoubleArrayElements = relDbls;
	fn.GetFloatArrayElements = getFlts;
	fn.ReleaseFloatArrayElements = relFlts;
	fn.SetDoubleArrayRegion = setDbls;
	env = &fn;

	// a click train with some tail, so every mode has something to crop and shift
	float ir[1000] = {0};
	for (int i = 100; i < 110; i++) ir[i] = 1e-3f;
	ir[110] = 1.0f;
	for (int i = 111; i < 300; i++) ir[i] = 3.16e-4f * (float)cos(i * 0.37);
	for (int i = 300; i < 1000; i++) ir[i] = 1e-6f;
	float st[2000], q[4000], tri[3000];
	for (int i = 0; i < 1000; i++) { st[2 * i] = ir[i]; st[2 * i + 1] = ir[(i + 7) % 1000] * 0.5f; }
	for (int i = 0; i < 1000; i++) for (int c = 0; c < 4; c++) q[4 * i + c] = ir[(i + 3 * c) % 1000];
	for (int i = 0; i < 1000; i++) for (int c = 0; c < 3; c++) tri[3 * i + c] = ir[(i + c) % 1000];
	writeWav("irl_mono.wav", ir, 1000, 1, 48000);
	writeWav("irl_mono44.wav", ir, 1000, 1, 44100);
	writeWav("irl_stereo.wav", st, 1000, 2, 48000);
	writeWav("irl_quad.wav", q, 1000, 4, 48000);
	writeWav("irl_three.wav", tri, 1000, 3, 48000);
	{ FILE *f = fopen("irl_note.txt", "wb"); fputs("not audio", f); fclose(f); }

	const char *files[] = {"irl_mono.wav", "irl_mono44.wav", "irl_stereo.wav", "irl_quad.wav"};
	char label[64];
	for (int f = 0; f < 4; f++)
		for (int mode = 0; mode < 3; mode++)
		{
			snprintf(label, sizeof(label), "%s", files[f]);
			// mono in minimum phase mode runs the worker split with no workers
			leakCase(label, files[f], mode, 6, 0);
		}
	leakCase("advanced list of 5", "irl_stereo.wav", 0, 5, 1);
	leakCase("advanced list of 7", "irl_stereo.wav", 1, 7, 1);
	leakCase("3 channel file", "irl_three.wav", 0, 6, 1);
	leakCase("missing file", "irl_does_not_exist.wav", 0, 6, 1);
	leakCase("empty path", "", 0, 6, 1);
	leakCase("not an audio file", "irl_note.txt", 0, 6, 1);

	// bad delays: the loader overwrites the list and reports it invalid
	{
		int adv[6] = {-50, -60, 5000, 0, 0, 0}, info[4] = {0};
		jfloatArray out = call("irl_mono.wav", 0, adv, 6, info);
		CHECK(out && info[3] == 0 && adv[0] == -80 && adv[2] == 0, "bad delay: invalid reported, list reset (valid=%d adv0=%d)", info[3], adv[0]);
		freeFloats(out);
	}

	// the file-name resampler
	{
		long b0 = liveBlocks, y0 = liveBytes;
		int s0 = strOut;
		for (int r = 0; r < 20; r++)
		{
			jstring name = Java_me_timschneeberger_rootlessjamesdsp_interop_JdspImpResToolbox_OfflineAudioResample(
				&env, 0, (jstring)"./", (jstring)(r & 1 ? "irl_mono44.wav" : "irl_stereo.wav"), 32000);
			if (r == 0 && dump) printf("NAME %s\n", (const char *)name);
			free((void *)name);
		}
		CHECK(labs(liveBlocks - b0) <= 3 && strOut == s0, "OfflineAudioResample: %ld blocks, %d strings unreleased", liveBlocks - b0, strOut - s0);
		jstring name = Java_me_timschneeberger_rootlessjamesdsp_interop_JdspImpResToolbox_OfflineAudioResample(&env, 0, (jstring)"", (jstring)"x.wav", 32000);
		CHECK(name == 0 && strOut == s0, "OfflineAudioResample, empty folder: result %p, %d strings unreleased", (void *)name, strOut - s0);
		name = Java_me_timschneeberger_rootlessjamesdsp_interop_JdspImpResToolbox_OfflineAudioResample(&env, 0, (jstring)"./", (jstring)"", 32000);
		CHECK(name == 0 && strOut == s0, "OfflineAudioResample, empty name: result %p, %d strings unreleased", (void *)name, strOut - s0);
		remove("./32000_irl_mono44.wav");
		remove("./32000_irl_stereo.wav");
	}

	// The curve helpers behind the EQ and compander cards.
	{
		enum { NQ = 128, NP = 15, ND = 7 };
		double fr[NP], ga[NP], frd[ND], gad[ND], disp[NQ], re[NQ], im[NQ], dre[NQ], dim[NQ];
		float resp[NQ], respC[NQ], respI[NQ];
		for (int i = 0; i < NP; i++) { fr[i] = 25.0 * pow(1.55, i); ga[i] = 6.0 * sin(i * 0.9); }
		for (int i = 0; i < ND; i++) { frd[i] = 30.0 * pow(2.2, i); gad[i] = -3.0 * i; }
		for (int i = 0; i < NQ; i++) disp[i] = 20.0 * pow(1000.0, i / (double)(NQ - 1));
		Arr aF = {NP, fr}, aG = {NP, ga}, aFd = {ND, frd}, aGd = {ND, gad}, aD = {NQ, disp};
		Arr aR = {NQ, resp}, aRc = {NQ, respC}, aRi = {NQ, respI}, aRe = {NQ, re}, aIm = {NQ, im};
		long b0 = liveBlocks, y0 = liveBytes;
		int d0 = dblOut, f0 = fltOut;
		for (int r = 0; r < 60; r++)
		{
			for (int i = 0; i < NQ; i++) { resp[i] = respC[i] = respI[i] = 777.0f; re[i] = im[i] = 555.0; }
			Java_me_timschneeberger_rootlessjamesdsp_interop_JdspImpResToolbox_ComputeEqResponse(
				&env, 0, 15, (jdoubleArray)&aF, (jdoubleArray)&aG, r & 1, NQ, (jdoubleArray)&aD, (jfloatArray)&aR);
			Java_me_timschneeberger_rootlessjamesdsp_interop_JdspImpResToolbox_ComputeCompResponse(
				&env, 0, (jdoubleArray)&aFd, (jdoubleArray)&aGd, NQ, (jdoubleArray)&aD, (jfloatArray)&aRc);
			Java_me_timschneeberger_rootlessjamesdsp_interop_JdspImpResToolbox_ComputeIIREqualizerCplx(
				&env, 0, 48000, 2 + (r & 3), (jdoubleArray)&aF, (jdoubleArray)&aG, NQ, (jdoubleArray)&aD, (jdoubleArray)&aRe, (jdoubleArray)&aIm);
			Java_me_timschneeberger_rootlessjamesdsp_interop_JdspImpResToolbox_ComputeIIREqualizerResponse(
				&env, 0, NQ, (jdoubleArray)&aRe, (jdoubleArray)&aIm, (jfloatArray)&aRi);
			if (r == 0 && dump)
				printf("SUM curves eq %08x comp %08x iir %08x\n", sum(resp, NQ), sum(respC, NQ), sum(respI, NQ));
			if (r == 0)
			{
				int wrote = 1;
				for (int i = 0; i < NQ; i++)
					wrote = wrote && resp[i] != 777.0f && respC[i] != 777.0f && respI[i] != 777.0f && re[i] != 555.0 && im[i] != 555.0;
				CHECK(wrote, "curve helpers fill every output point");
			}
		}
		CHECK(dblOut == d0 && fltOut == f0 && labs(liveBlocks - b0) <= 3,
			"curve helpers: 60 rounds left %d double and %d float arrays unreleased (%ld blocks, %ld bytes)",
			dblOut - d0, fltOut - f0, liveBlocks - b0, liveBytes - y0);
	}

	CHECK(guardHits == 0, "no block was written before its start (%ld hits)", guardHits);
	remove("irl_mono.wav"); remove("irl_mono44.wav"); remove("irl_stereo.wav");
	remove("irl_quad.wav"); remove("irl_three.wav"); remove("irl_note.txt");
	printf("%s: %d failed\n", fails ? "FAILED" : "ALL PASSED", fails);
	return fails ? 1 : 0;
}
