#include <string.h>
#include <stdlib.h>
#include <errno.h>
#include <math.h>
#include <float.h>
#include "../jdsp_header.h"
double SOS_DF2Process(DirectForm2 *df2, double x1)
{
	double w1 = x1 - df2->a1*df2->v1L - df2->a2*df2->v2L;
	double y1 = df2->b0*w1 + df2->b1*df2->v1L + df2->b2*df2->v2L;
	df2->v2L = df2->v1L;
	df2->v1L = w1;
	return y1;
}
void SOS_DF2_StereoProcess(DirectForm2 *df2, double x1, double x2, double *Out_y1, double *Out_y2)
{
	double w1 = x1 - df2->a1*df2->v1L - df2->a2*df2->v2L;
	double y1 = df2->b0*w1 + df2->b1*df2->v1L + df2->b2*df2->v2L;
	df2->v2L = df2->v1L;
	df2->v1L = w1;
	*Out_y1 = y1;
	double w2 = x2 - df2->a1*df2->v1R - df2->a2*df2->v2R;
	double y2 = df2->b0*w2 + df2->b1*df2->v1R + df2->b2*df2->v2R;
	df2->v2R = df2->v1R;
	df2->v1R = w2;
	*Out_y2 = y2;
}
int countChars(char* s, char c)
{
	return *s == '\0' ? 0 : countChars(s + 1, c) + (*s == c);
}
int get_doubleVDC(char *val, double *F)
{
	char *eptr;
	errno = 0;
	double f = strtod(val, &eptr);
	if (eptr != val && errno != ERANGE)
	{
		*F = f;
		return 1;
	}
	return 0;
}
int DDCParser(char *DDCString, DirectForm2 **ptrdf441, DirectForm2 **ptrdf48)
{
	char *fs44_1 = strstr(DDCString, "SR_44100");
	char *fs48 = strstr(DDCString, "SR_48000");
	if (!fs44_1 || !fs48)
		return 0;
	// Each section ends where the other one starts, or at the end of the
	// string. The parse loops below stop there, so a section with too few
	// numbers can neither take the digits out of the next "SR_" label nor
	// read past the terminator. Counting to the end of the string instead
	// would count both sections when SR_48000 comes first.
	char *end = DDCString + strlen(DDCString);
	char *end441 = fs48 > fs44_1 ? fs48 : end;
	char *end48 = fs44_1 > fs48 ? fs44_1 : end;
	int numberCount = 1;
	for (char *c = fs48; c < end48; c++)
		numberCount += *c == ',';
	int sosCount = numberCount / 5;
	if (!sosCount)
		return 0;
	// Parse exactly sosCount * 5 numbers per section. Running to numberCount
	// would write past each array whenever the count is not a multiple of 5
	// (a trailing comma, a sixth number on a line).
	int limit = sosCount * 5;
	DirectForm2 *df441 = (DirectForm2*)malloc(sosCount * sizeof(DirectForm2));
	DirectForm2 *df48 = (DirectForm2*)malloc(sosCount * sizeof(DirectForm2));
	memset(df441, 0, sosCount * sizeof(DirectForm2));
	memset(df48, 0, sosCount * sizeof(DirectForm2));
	double number;
	int i = 0;
	int counter = 0;
	int b0b1b2a1a2 = 0;
	char *startingPoint = fs44_1 + 9;
	while (counter < limit && startingPoint < end441)
	{
		if (get_doubleVDC(startingPoint, &number))
		{
			double val = strtod(startingPoint, &startingPoint);
			counter++;
			if (!b0b1b2a1a2)
				df441[i].b0 = val;
			else if (b0b1b2a1a2 == 1)
				df441[i].b1 = val;
			else if (b0b1b2a1a2 == 2)
				df441[i].b2 = val;
			else if (b0b1b2a1a2 == 3)
				df441[i].a1 = -val;
			else if (b0b1b2a1a2 == 4)
			{
				df441[i].a2 = -val;
				i++;
			}
			b0b1b2a1a2++;
			if (b0b1b2a1a2 == 5)
				b0b1b2a1a2 = 0;
		}
		else
			startingPoint++;
	}
	if (counter < limit) // the 44.1 kHz section ran out of numbers
	{
		free(df441);
		free(df48);
		return 0;
	}
	i = 0;
	counter = 0;
	b0b1b2a1a2 = 0;
	startingPoint = fs48 + 9;
	while (counter < limit && startingPoint < end48)
	{
		if (get_doubleVDC(startingPoint, &number))
		{
			double val = strtod(startingPoint, &startingPoint);
			counter++;
			if (!b0b1b2a1a2)
				df48[i].b0 = val;
			else if (b0b1b2a1a2 == 1)
				df48[i].b1 = val;
			else if (b0b1b2a1a2 == 2)
				df48[i].b2 = val;
			else if (b0b1b2a1a2 == 3)
				df48[i].a1 = -val;
			else if (b0b1b2a1a2 == 4)
			{
				df48[i].a2 = -val;
				i++;
			}
			b0b1b2a1a2++;
			if (b0b1b2a1a2 == 5)
				b0b1b2a1a2 = 0;
		}
		else
			startingPoint++;
	}
	if (counter < limit) // and the same for the 48 kHz section
	{
		free(df441);
		free(df48);
		return 0;
	}
	*ptrdf441 = df441;
	*ptrdf48 = df48;
	return sosCount;
}
void complexMultiplicationRI(double *zReal, double *zImag, double xReal, double xImag, double yReal, double yImag)
{
	*zReal = xReal * yReal - xImag * yImag;
	*zImag = xReal * yImag + xImag * yReal;
}
void complexDivisionRI(double *zReal, double *zImag, double xReal, double xImag, double yReal, double yImag)
{
	*zReal = (xReal * yReal + xImag * yImag) / (yReal * yReal + yImag * yImag);
	*zImag = (xImag * yReal - xReal * yImag) / (yReal * yReal + yImag * yImag);
}
// Analytical magnitude response of digital filters
void DigitalFilterMagnitudeResponsedB(DirectForm2 *IIR, int section, double *magnitude, int NumPts)
{
	double Arg;
	double z1Real, z1Imag, z2Real, z2Imag, HofZReal, HofZImag, DenomReal, DenomImag, tmpReal, tmpImag;
	for (int j = 0; j < NumPts; j++)
	{
		Arg = M_PI * (double)j / (double)NumPts;
		z1Real = cos(Arg), z1Imag = -sin(Arg);
		complexMultiplicationRI(&z2Real, &z2Imag, z1Real, z1Imag, z1Real, z1Imag);
		HofZReal = 1.0, HofZImag = 0.0;
		tmpReal = IIR[section].b0 + IIR[section].b1 * z1Real + IIR[section].b2 * z2Real;
		tmpImag = IIR[section].b1 * z1Imag + IIR[section].b2 * z2Imag;
		complexMultiplicationRI(&HofZReal, &HofZImag, HofZReal, HofZImag, tmpReal, tmpImag);
		DenomReal = 1.0 + IIR[section].a1 * z1Real + IIR[section].a2 * z2Real;
		DenomImag = IIR[section].a1 * z1Imag + IIR[section].a2 * z2Imag;
		if (sqrt(DenomReal * DenomReal + DenomImag * DenomImag) < DBL_EPSILON)
			magnitude[j] = 0.0;
		else
		{
			complexDivisionRI(&HofZReal, &HofZImag, HofZReal, HofZImag, DenomReal, DenomImag);
			magnitude[j] = 20.0 * log10(sqrt(HofZReal * HofZReal + HofZImag * HofZImag));
		}
	}
}
// DDC resampler
void designPeakingFilter(double dbGain, double centreFreq, double fs, double dBandwidthOrQOrS, double *b0, double *b1, double *b2, double *a1, double *a2)
{
	if (centreFreq <= DBL_EPSILON || fs <= DBL_EPSILON)
		return;
	const double at1d3 = atanh(1.0 / 3.0);
	double lingain = pow(10.0, dbGain / 40.0);
	double omega = (6.2831853071795862 * centreFreq) / fs;
	double num3 = sin(omega);
	double cs = cos(omega);
	double alpha = num3 * sinh((at1d3 * dBandwidthOrQOrS * omega) / num3);
	double B0 = 1.0 + (alpha * lingain);
	double B1 = -2.0 * cs;
	double B2 = 1.0 - (alpha * lingain);
	double A0 = 1.0 + (alpha / lingain);
	double A1 = -2.0 * cs;
	double A2 = 1.0 - (alpha / lingain);
	*b0 = B0 / A0;
	*b1 = B1 / A0;
	*b2 = B2 / A0;
	*a1 = A1 / A0;
	*a2 = A2 / A0;
}
int PeakingFilterResampler(DirectForm2 *inputIIR, double inFs, DirectForm2 **resampledIIR, double outFs, int sosCount)
{
	const int filterTestLength = 32768;
	double *magnitude = (double*)malloc(filterTestLength * sizeof(double));
	int i;
	int outSOSCount = 0;
	double *cell[3];
	for (i = 0; i < 3; i++)
		cell[i] = (double*)malloc(sosCount * sizeof(double));
	for (i = 0; i < sosCount; i++)
	{
		DigitalFilterMagnitudeResponsedB(inputIIR, i, magnitude, filterTestLength);
		double absoluteMax = fabs(magnitude[0]);
		double centreFreq = 0.0;
		int index = 0;
		for (int c = 1; c < filterTestLength; c++)
		{
			if (fabs(magnitude[c]) > absoluteMax)
			{
				absoluteMax = fabs(magnitude[c]);
				index = c;
				centreFreq = round(c * (inFs / filterTestLength / 2.0));
			}
		}
		if (centreFreq < DBL_EPSILON)
			centreFreq = DBL_EPSILON;
		if (fabs(inputIIR[i].b1) < DBL_EPSILON)
		{
			if (inputIIR[i].b1 < 0.0)
				inputIIR[i].b1 = -DBL_EPSILON;
			else
				inputIIR[i].b1 = DBL_EPSILON;
		}
		double omega = (6.2831853071795862 * centreFreq) / inFs;
		double A0 = (-2.0 * cos(omega)) / inputIIR[i].b1;
		double lingain = pow(10.0, magnitude[index] / 40.0);
		double num3 = sin(omega);
		double bandwidth = ((asinh(((A0 - 1.0) * lingain) / num3) * num3) / omega) / 0.34657359027997264;
		if (bandwidth > 98.8 - DBL_EPSILON)
			bandwidth = 98.8;
		if (centreFreq < outFs - DBL_EPSILON)
			outSOSCount++;
		cell[0][i] = magnitude[index];
		cell[1][i] = centreFreq;
		cell[2][i] = bandwidth;
	}
	free(magnitude);
	DirectForm2 *temp = (DirectForm2*)malloc(outSOSCount * sizeof(DirectForm2));
	temp = (DirectForm2 *)malloc(outSOSCount * sizeof(DirectForm2));
	memset(temp, 0, outSOSCount * sizeof(DirectForm2));
	for (i = 0; i < outSOSCount; i++)
		designPeakingFilter(cell[0][i], cell[1][i], outFs, cell[2][i], &temp[i].b0, &temp[i].b1, &temp[i].b2, &temp[i].a1, &temp[i].a2);
	for (i = 0; i < 3; i++)
		free(cell[i]);
	*resampledIIR = temp;
	return outSOSCount;
}
void DDCConstructor(JamesDSPLib *jdsp)
{
	jdsp->vdcFl.oldFile = 0;
	jdsp->vdcFl.sosPointer = 0;
	jdsp->vdcFl.usedSOSCount = 0;
}
void DDCDestructor(JamesDSPLib *jdsp)
{
	if (jdsp->vdcFl.sosPointer)
	{
		free(jdsp->vdcFl.sosPointer);
		jdsp->vdcFl.sosPointer = 0;
	}
	if (jdsp->vdcFl.oldFile)
	{
		free(jdsp->vdcFl.oldFile);
		jdsp->vdcFl.oldFile = 0;
	}
}
int DDCRefresh(JamesDSPLib *jdsp, char *inStr)
{
	if (!inStr)
		return 0;
	DirectForm2 *df441 = 0, *df48 = 0;
	int sosCount = DDCParser(inStr, &df441, &df48);
	if (!sosCount)
		return 0;
	DirectForm2 *bk = jdsp->vdcFl.sosPointer;
	if (jdsp->fs == 44100.0f && df441)
	{
		jdsp->vdcFl.sosPointer = df441;
		jdsp->vdcFl.usedSOSCount = sosCount;
		free(df48);
	}
	else if (jdsp->fs == 48000.0f && df48)
	{
		jdsp->vdcFl.sosPointer = df48;
		jdsp->vdcFl.usedSOSCount = sosCount;
		free(df441);
	}
	else
	{
		DirectForm2 *dfResampled;
		int resampledSOSCount = PeakingFilterResampler(df48, 48000.0, &dfResampled, jdsp->fs, sosCount);
		jdsp->vdcFl.usedSOSCount = resampledSOSCount;
		jdsp->vdcFl.sosPointer = dfResampled;
		free(df441);
		free(df48);
	}
	if (bk)
		free(bk);
	return 1;
}
int DDCEnable(JamesDSPLib *jdsp, char enable)
{
	int success = 1;
	if (jdsp->ddcForceRefresh)
	{
		success = DDCRefresh(jdsp, jdsp->vdcFl.oldFile);
		jdsp->ddcForceRefresh = 0;
	}
	if (!success || !jdsp->vdcFl.usedSOSCount || !jdsp->vdcFl.sosPointer)
	{
		jdsp->ddcEnabled = 0;
		return -1;
	}
	else
	{
		if (enable)
			jdsp->ddcEnabled = 1;
		return 1;
	}
}
void DDCDisable(JamesDSPLib *jdsp)
{
	jdsp->ddcEnabled = 0;
}
int DDCStringParser(JamesDSPLib *jdsp, char *newStr)
{
	jdsp_lock(jdsp);
	if (jdsp->vdcFl.oldFile)
	{
		if (!strcmp(jdsp->vdcFl.oldFile, newStr))
		{
			jdsp_unlock(jdsp);
			return 0;
		}
	}
	if (jdsp->vdcFl.sosPointer)
	{
		free(jdsp->vdcFl.sosPointer);
		jdsp->vdcFl.usedSOSCount = 0;
		jdsp->vdcFl.sosPointer = 0;
	}
	int success = DDCRefresh(jdsp, newStr);
	if (!success)
	{
		if (jdsp->vdcFl.oldFile)
		{
			free(jdsp->vdcFl.oldFile);
			jdsp->vdcFl.oldFile = 0;
		}
		jdsp_unlock(jdsp);
		return -1;
	}
	if (jdsp->vdcFl.oldFile)
		free(jdsp->vdcFl.oldFile);
	size_t stLe = strlen(newStr);
	jdsp->vdcFl.oldFile = (char*)malloc(stLe + 1);
	strncpy(jdsp->vdcFl.oldFile, newStr, stLe);
	jdsp->vdcFl.oldFile[stLe] = '\0';
	jdsp_unlock(jdsp);
	return 1;
}
/* One section for one channel: the arithmetic of SOS_DF2_StereoProcess. */
#define DDC_STEP(x, b0, b1, b2, a1, a2, v1, v2) \
	do { \
		double w = x - a1*v1 - a2*v2; \
		double yv = b0*w + b1*v1 + b2*v2; \
		v2 = v1; \
		v1 = w; \
		x = yv; \
	} while (0)
/* Runs up to four consecutive sections over a block of doubles, in step: each
   frame goes through all of them before the next frame starts, which is the
   order the cascade always had, so the result is the same. The recurrences of
   the sections are independent of one another and overlap in the CPU, and the
   coefficients and state stay in registers. */
static void ddcRunSections(DirectForm2 *sos, int count, double *bufL, double *bufR, size_t len)
{
	if (count == 4)
	{
		DirectForm2 *pa = &sos[0], *pb = &sos[1], *pc = &sos[2], *pd = &sos[3];
		const double b0a = pa->b0, b1a = pa->b1, b2a = pa->b2, a1a = pa->a1, a2a = pa->a2;
		const double b0b = pb->b0, b1b = pb->b1, b2b = pb->b2, a1b = pb->a1, a2b = pb->a2;
		const double b0c = pc->b0, b1c = pc->b1, b2c = pc->b2, a1c = pc->a1, a2c = pc->a2;
		const double b0d = pd->b0, b1d = pd->b1, b2d = pd->b2, a1d = pd->a1, a2d = pd->a2;
		double v1La = pa->v1L, v2La = pa->v2L, v1Ra = pa->v1R, v2Ra = pa->v2R;
		double v1Lb = pb->v1L, v2Lb = pb->v2L, v1Rb = pb->v1R, v2Rb = pb->v2R;
		double v1Lc = pc->v1L, v2Lc = pc->v2L, v1Rc = pc->v1R, v2Rc = pc->v2R;
		double v1Ld = pd->v1L, v2Ld = pd->v2L, v1Rd = pd->v1R, v2Rd = pd->v2R;
		for (size_t i = 0; i < len; i++)
		{
			double xL = bufL[i], xR = bufR[i];
			DDC_STEP(xL, b0a, b1a, b2a, a1a, a2a, v1La, v2La);
			DDC_STEP(xR, b0a, b1a, b2a, a1a, a2a, v1Ra, v2Ra);
			DDC_STEP(xL, b0b, b1b, b2b, a1b, a2b, v1Lb, v2Lb);
			DDC_STEP(xR, b0b, b1b, b2b, a1b, a2b, v1Rb, v2Rb);
			DDC_STEP(xL, b0c, b1c, b2c, a1c, a2c, v1Lc, v2Lc);
			DDC_STEP(xR, b0c, b1c, b2c, a1c, a2c, v1Rc, v2Rc);
			DDC_STEP(xL, b0d, b1d, b2d, a1d, a2d, v1Ld, v2Ld);
			DDC_STEP(xR, b0d, b1d, b2d, a1d, a2d, v1Rd, v2Rd);
			bufL[i] = xL;
			bufR[i] = xR;
		}
		pa->v1L = v1La; pa->v2L = v2La; pa->v1R = v1Ra; pa->v2R = v2Ra;
		pb->v1L = v1Lb; pb->v2L = v2Lb; pb->v1R = v1Rb; pb->v2R = v2Rb;
		pc->v1L = v1Lc; pc->v2L = v2Lc; pc->v1R = v1Rc; pc->v2R = v2Rc;
		pd->v1L = v1Ld; pd->v2L = v2Ld; pd->v1R = v1Rd; pd->v2R = v2Rd;
		return;
	}
	for (int j = 0; j < count; j++)
	{
		DirectForm2 *df2 = &sos[j];
		const double b0 = df2->b0, b1 = df2->b1, b2 = df2->b2;
		const double a1 = df2->a1, a2 = df2->a2;
		double v1L = df2->v1L, v2L = df2->v2L, v1R = df2->v1R, v2R = df2->v2R;
		for (size_t i = 0; i < len; i++)
		{
			double xL = bufL[i], xR = bufR[i];
			DDC_STEP(xL, b0, b1, b2, a1, a2, v1L, v2L);
			DDC_STEP(xR, b0, b1, b2, a1, a2, v1R, v2R);
			bufL[i] = xL;
			bufR[i] = xR;
		}
		df2->v1L = v1L; df2->v2L = v2L; df2->v1R = v1R; df2->v2R = v2R;
	}
}
/* The value handed from one section to the next is a double, so a chunk of
   frames is held in a double scratch block rather than rounded to float
   between sections. */
#define DDC_CHUNK 256
void DDCProcess(JamesDSPLib *jdsp, size_t n)
{
	const int count = jdsp->vdcFl.usedSOSCount;
	if (count)
	{
		double bufL[DDC_CHUNK], bufR[DDC_CHUNK];
		float *left = jdsp->tmpBuffer[0];
		float *right = jdsp->tmpBuffer[1];
		for (size_t base = 0; base < n; base += DDC_CHUNK)
		{
			const size_t len = n - base < DDC_CHUNK ? n - base : DDC_CHUNK;
			for (size_t i = 0; i < len; i++)
			{
				bufL[i] = (double)left[base + i];
				bufR[i] = (double)right[base + i];
			}
			int done = 0;
			for (; count - done >= 4; done += 4)
				ddcRunSections(jdsp->vdcFl.sosPointer + done, 4, bufL, bufR, len);
			if (done < count)
				ddcRunSections(jdsp->vdcFl.sosPointer + done, count - done, bufL, bufR, len);
			for (size_t i = 0; i < len; i++)
			{
				left[base + i] = (float)bufL[i];
				right[base + i] = (float)bufR[i];
			}
		}
	}
}
