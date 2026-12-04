/*
 * dcraw_bridge.c — Wrap dcraw.c so its `main` is exposed as `dcraw_main`
 * without colliding with the host process's main().
 *
 * We also stub out a few platform-specific calls dcraw expects but Android
 * doesn't ship (or we want to override).
 */
#include <stdio.h>

/* Rename main to dcraw_main before including dcraw.c */
#define main dcraw_main

/* Tell dcraw we don't want these optional dependencies. */
#ifndef NO_JASPER
#define NO_JASPER
#endif
#ifndef NO_LCMS
#define NO_LCMS
#endif
#ifndef NO_JPEG
#define NO_JPEG
#endif

#include "dcraw.c"

#undef main
