#include "EELStdOutExtension.h"
#include "Effects/eel2/ns-eel.h"
#include <pthread.h>

// The handler is process wide, and an old engine can be freed while the next
// one is already installed, so the pair is read and written under a lock. The
// handler runs under it too: a clear then waits for a print in flight, and the
// owner can be deleted right after without a late call reaching it. The handler
// only forwards the text to Java and never sets or clears the handler itself.
static pthread_mutex_t _stdOutLock = PTHREAD_MUTEX_INITIALIZER;
static stdOutHandler _stdOutHandlerPtr = NULL;
static void* _stdOutHandlerUserPtr = NULL;

void writeCircularStringBuf(char *cmdCur)
{
    pthread_mutex_lock(&_stdOutLock);
    if(_stdOutHandlerPtr != NULL)
    {
        _stdOutHandlerPtr(cmdCur, _stdOutHandlerUserPtr);
    }
    pthread_mutex_unlock(&_stdOutLock);
}

void setStdOutHandler(stdOutHandler funcPtr, void* userData)
{
    pthread_mutex_lock(&_stdOutLock);
    _stdOutHandlerPtr = funcPtr;
    _stdOutHandlerUserPtr = userData;
    pthread_mutex_unlock(&_stdOutLock);
}

int clearStdOutHandlerIfOwner(void* userData)
{
    int cleared = 0;
    pthread_mutex_lock(&_stdOutLock);
    if(_stdOutHandlerUserPtr == userData)
    {
        _stdOutHandlerPtr = NULL;
        _stdOutHandlerUserPtr = NULL;
        cleared = 1;
    }
    pthread_mutex_unlock(&_stdOutLock);
    return cleared;
}

int isStdOutHandlerSet()
{
    int set;
    pthread_mutex_lock(&_stdOutLock);
    set = _stdOutHandlerPtr != NULL;
    pthread_mutex_unlock(&_stdOutLock);
    return set;
}
