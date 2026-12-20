/*
 * glibc audit library (LD_AUDIT) for the per-program GPU option: every
 * load of a library named libvulkan.so.1 or libvulkan.so, by name or by
 * path, goes to libhybris's libvulkan instead. Chromium's ANGLE and
 * Electron load the Khronos loader they ship next to their binary by
 * full path; that loader finds no driver here, and mixing it with
 * libhybris's breaks Vulkan instances. See notes/gpu-programs.md.
 */
#define _GNU_SOURCE
#include <link.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#define DEFAULT_TARGET "/usr/lib/hybris/libvulkan.so.1"

unsigned int la_version(unsigned int version)
{
    return version < LAV_CURRENT ? version : LAV_CURRENT;
}

char *la_objsearch(const char *name, uintptr_t *cookie, unsigned int flag)
{
    (void)cookie;
    if (flag != LA_SER_ORIG || !name)
        return (char *)name;
    const char *slash = strrchr(name, '/');
    const char *base = slash ? slash + 1 : name;
    if (strcmp(base, "libvulkan.so.1") != 0 && strcmp(base, "libvulkan.so") != 0)
        return (char *)name;
    const char *target = getenv("TAWC_VULKAN_LIBRARY");
    if (!target || target[0] != '/')
        target = DEFAULT_TARGET;
    return (char *)target;
}
