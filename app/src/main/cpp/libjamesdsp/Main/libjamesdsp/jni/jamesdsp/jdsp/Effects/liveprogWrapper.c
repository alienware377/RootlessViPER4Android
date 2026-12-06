void NSEEL_HOSTSTUB_EnterMutex() { }
void NSEEL_HOSTSTUB_LeaveMutex() { }
#include "../jdsp_header.h"
#include <string.h>
extern void initFFTData();
// Slot 0 is the original engine; 1..JDSP_LIVEPROG_EXTRA are the chained ones.
static LiveProg *LiveProgSlot(JamesDSPLib *jdsp, int slot)
{
	if (slot <= 0)
		return &jdsp->eel;
	if (slot > JDSP_LIVEPROG_EXTRA)
		return &jdsp->eel;
	return &jdsp->eelExtra[slot - 1];
}
void LiveProgConstructorSlot(JamesDSPLib *jdsp, int slot)
{
	LiveProg *pg = LiveProgSlot(jdsp, slot);
    pg->active = 1;
	pg->compileSucessfully = 0;
	pg->codehandleInit = 0;
	pg->codehandleProcess = 0;
	pg->vm = NSEEL_VM_alloc(); // create virtual machine
	pg->vmFs = NSEEL_VM_regvar(pg->vm, "srate");
	*pg->vmFs = jdsp->fs;
	pg->input1 = NSEEL_VM_regvar(pg->vm, "spl0");
	pg->input2 = NSEEL_VM_regvar(pg->vm, "spl1");
}
void LiveProgDestructorSlot(JamesDSPLib *jdsp, int slot)
{
	LiveProg *pg = LiveProgSlot(jdsp, slot);
	if (pg->vm)
	{
		NSEEL_code_free(pg->codehandleInit);
		NSEEL_code_free(pg->codehandleProcess);
		NSEEL_VM_free(pg->vm);
		pg->vm = 0;
		pg->codehandleInit = 0;
		pg->codehandleProcess = 0;
		pg->compileSucessfully = 0;
	}
}

void LiveProgConstructor(JamesDSPLib *jdsp)
{
	LiveProgConstructorSlot(jdsp, 0);
	for (int i = 1; i <= JDSP_LIVEPROG_EXTRA; i++)
		LiveProgConstructorSlot(jdsp, i);
}

void LiveProgDestructor(JamesDSPLib *jdsp)
{
	LiveProgDestructorSlot(jdsp, 0);
	for (int i = 1; i <= JDSP_LIVEPROG_EXTRA; i++)
		LiveProgDestructorSlot(jdsp, i);
}
void LiveProgEnableSlot(JamesDSPLib *jdsp, int slot)
{
	LiveProg *pg = LiveProgSlot(jdsp, slot);
	if (pg->vmFs)
		*pg->vmFs = jdsp->fs;
	if (slot <= 0)
		jdsp->liveprogEnabled = 1;
	else if (slot <= JDSP_LIVEPROG_EXTRA)
		jdsp->liveprogExtraEnabled[slot - 1] = 1;
}

void LiveProgDisableSlot(JamesDSPLib *jdsp, int slot)
{
	if (slot <= 0)
		jdsp->liveprogEnabled = 0;
	else if (slot <= JDSP_LIVEPROG_EXTRA)
		jdsp->liveprogExtraEnabled[slot - 1] = 0;
}

void LiveProgEnable(JamesDSPLib *jdsp)
{
	LiveProgEnableSlot(jdsp, 0);
}

void LiveProgDisable(JamesDSPLib *jdsp)
{
	LiveProgDisableSlot(jdsp, 0);
}
static int LiveProgLoadCodeSlot(JamesDSPLib *jdsp, int slot, char *codeTextInit, char *codeTextProcess)
{
	LiveProg *pg = LiveProgSlot(jdsp, slot);
	pg->compileSucessfully = 0;
	compileContext *ctx = (compileContext*)pg->vm;
	NSEEL_VM_freevars(pg->vm);
	NSEEL_init_memRegion(pg->vm);
	NSEEL_VM_clearRam(pg->vm);
	pg->vmFs = NSEEL_VM_regvar(pg->vm, "srate");
	*pg->vmFs = jdsp->fs;
	pg->input1 = NSEEL_VM_regvar(pg->vm, "spl0");
	pg->input2 = NSEEL_VM_regvar(pg->vm, "spl1");
	if (pg->codehandleInit)
	{
		NSEEL_code_free(pg->codehandleInit);
		pg->codehandleInit = 0;
	}
	if (pg->codehandleProcess)
	{
		NSEEL_code_free(pg->codehandleProcess);
		pg->codehandleProcess = 0;
	}
	ctx->functions_common = 0;
	// A script that transforms gets the FFT tables now, on the loading thread,
	// rather than on its first block of audio.
	if (strstr(codeTextInit, "fft") || strstr(codeTextProcess, "fft"))
		initFFTData();
	pg->codehandleInit = NSEEL_code_compile_ex(pg->vm, codeTextInit, 0, 1);
	if (!pg->codehandleInit)
	{
		pg->compileSucessfully = 0;
		return -1;
	}
	NSEEL_code_execute(pg->codehandleInit);
	pg->codehandleProcess = NSEEL_code_compile(pg->vm, codeTextProcess, 0);
	if (pg->codehandleInit && pg->codehandleProcess)
	{
		if (pg->codehandleProcess)
			pg->compileSucessfully = 1;
		else
			pg->compileSucessfully = 0;
	}
	else
	{
		pg->compileSucessfully = 0;
		return -3;
	}
	return 1;
}
const char* checkErrorCode(int errCode)
{
	switch (errCode)
	{
	case 0:
		return "@init section not found";
	case -1:
		return "Syntax error at @init section";
	case -2:
		return "@sample section not found";
	case -3:
		return "Syntax error at @sample section";
	default:
		return "No syntax errors detected";
	}
}
int LiveProgStringParserSlot(JamesDSPLib *jdsp, int slot, char *eelCode)
{
	jdsp_lock(jdsp);
	long long strLen = (long long)strlen(eelCode);
	const char *initSegment = strstr(eelCode, "@init");
	if (!initSegment)
	{
		jdsp_unlock(jdsp);
		return 0;
	}
	else
		initSegment += 6;
	const char *processSegment = strstr(eelCode, "@sample");
	if (!processSegment)
	{
		jdsp_unlock(jdsp);
		return -2;
	}
	else
		processSegment += 8;
	char *codeTextInit = (char*)malloc(strLen * sizeof(char));
	char *codeTextProcess = (char*)malloc(strLen * sizeof(char));
	memset(codeTextInit, 0, strLen * sizeof(char));
	memset(codeTextProcess, 0, strLen * sizeof(char));
	int errorMsg = 1;
	if (initSegment && processSegment)
	{
		if (initSegment < processSegment)
		{
			long long cpyLen = processSegment - initSegment - (8 + 1);
			if (cpyLen > 0)
				strncpy(codeTextInit, initSegment, cpyLen);
			if (processSegment - eelCode < strLen)
			{
				strcpy(codeTextProcess, processSegment);
			}
			errorMsg = LiveProgLoadCodeSlot(jdsp, slot, codeTextInit, codeTextProcess);
		}
		else
		{
			strcpy(codeTextInit, initSegment);
			long long cpyLen = initSegment - processSegment - (6 + 1);
			if (cpyLen > 0)
				strncpy(codeTextProcess, processSegment, cpyLen);
			errorMsg = LiveProgLoadCodeSlot(jdsp, slot, codeTextInit, codeTextProcess);
		}
	}
	free(codeTextInit);
	free(codeTextProcess);
	jdsp_unlock(jdsp);
	return errorMsg;
}
void LiveProgProcessSlot(JamesDSPLib *jdsp, int slot, size_t n)
{
	LiveProg *eel = LiveProgSlot(jdsp, slot);
    if (eel->compileSucessfully && eel->active)
	{
		for (size_t i = 0; i < n; i++)
		{
			*eel->input1 = jdsp->tmpBuffer[0][i];
			*eel->input2 = jdsp->tmpBuffer[1][i];
				NSEEL_code_execute(eel->codehandleProcess);
			    // Prevent broken scripts (returning NaN or inf) causing permanent audio loss
			    if(isinf((float)*eel->input1) || isnan((float)*eel->input1))
				jdsp->tmpBuffer[0][i] = 0;
			    else
				jdsp->tmpBuffer[0][i] = (float)*eel->input1;
		
			    if(isinf((float)*eel->input2) || isnan((float)*eel->input2))
				jdsp->tmpBuffer[1][i] = 0;
			    else
				jdsp->tmpBuffer[1][i] = (float)*eel->input2;
		}
	}
}

int LiveProgStringParser(JamesDSPLib *jdsp, char *eelCode)
{
	return LiveProgStringParserSlot(jdsp, 0, eelCode);
}

void LiveProgProcess(JamesDSPLib *jdsp, size_t n)
{
	LiveProgProcessSlot(jdsp, 0, n);
}
