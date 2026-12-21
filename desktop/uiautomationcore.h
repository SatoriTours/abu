/* Leaf's select_uia.h declares its own struct UiaRect after including the
 * SDK. Newer MinGW headers also declare it. Keep the SDK's tag private to
 * that include in select_provider.c, leaving Leaf's four-double ABI intact.
 * Nim puts the project directory before system headers on the search path. */
#if defined(__MINGW32__) && defined(LEAF_SELECT_UIA_H)
#define UiaRect AbuMinGWUiaRect
#include_next <uiautomationcore.h>
#undef UiaRect
#else
#include_next <uiautomationcore.h>
#endif
