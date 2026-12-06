#ifndef EELSTDOUTEXTENSION_H
#define EELSTDOUTEXTENSION_H

typedef void (*stdOutHandler)(const char*, void*);

extern void setStdOutHandler(stdOutHandler funcPtr, void* userData);
// Clears the handler only if it was installed with this userData. Returns 1 if it was cleared.
extern int clearStdOutHandlerIfOwner(void* userData);
extern int isStdOutHandlerSet();

#endif // EELSTDOUTEXTENSION_H
