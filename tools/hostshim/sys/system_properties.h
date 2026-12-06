/* Host (Linux) stand-in for the NDK's <sys/system_properties.h>, used only by
 * tools/run_harnesses.sh. No property is ever set on the host. */
#ifndef HOSTSHIM_SYS_SYSTEM_PROPERTIES_H
#define HOSTSHIM_SYS_SYSTEM_PROPERTIES_H
#define PROP_VALUE_MAX 92
static inline int __system_property_get(const char *name, char *value)
{
    (void)name;
    value[0] = '\0';
    return 0;
}
#endif
