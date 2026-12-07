#pragma once
// The guest addresses the runtime names for the current title. The runtime hooks
// the title's own functions by address; a hook whose address is not defined here
// is compiled out, and the generic kernel, GPU and audio layers run without it.
//
// The values below were first derived for PES 2017 (Europe, title update 0). Anything
// still marked "PES" is NOT valid for this game and must be re-derived from its image
// with tools/find_in_title.py before it is relied on.
//
// A function entry is the bare hex address, without 0x, so GUEST_HOOK can paste
// it onto sub_ / __imp__sub_ / 0x.

#define PES17_TITLE_NAME  "Watch Dogs"
#define T_ENTRY_POINT   0x82155C30u          // the XEX header's ENTRY_POINT (from the decoded image's build log)

// ---- D3D9 hooks: not located for this game yet -----------------------------
// PES's addresses were 823F98E0 (present) and 823F70F8 (wait for fence); neither
// exists here, which is what broke linking. Define these again once the
// equivalent functions have been found in this game's image.
// #define T_D3D_Present          ........
// #define T_D3D_ArenaWait        ........
// #define T_D3D_BlockOnFence     ........

// Data the diagnostics read; zero means "not derived for this title".
#define T_DATA_DeviceTable     0u
#define T_DATA_ClientStates    0u
#define T_CLIENT_VALID         0u
#define T_CLIENT_ORIGIN        0u
#define T_CLIENT_ANGLES        0u

// Import records of the data variables the runtime fills in (kernel.cpp): the
// word at this address is the XEX import record (0x0001<ordinal>) until the
// runtime replaces it with a pointer. Found by parsing the XEX import table.
// PES values, NOT re-derived for this game yet: do not trust them at runtime.
#define T_DATA_TimeStampBundlePtr  0x82000720u   // KeTimeStampBundle, ordinal 0xAD   (PES)
#define T_DATA_DebugMonitorPtr     0x82000654u   // KeDebugMonitorData, ordinal 0x59  (PES)

// The title's 16:9 aspect floats (used only when PES17_ASPECT is set).
// PES addresses, NOT valid for this game yet.
#define T_DATA_Aspect16x9      0x82042C08u
#define T_DATA_Aspect16x9b     0x8234808Cu

// Hooking a recompiled function by address: GUEST_HOOK(T_x) { ... GUEST_ORIG(T_x)(ctx, base); }
#define PES17_CAT_(a, b) a##b
#define PES17_CAT(a, b) PES17_CAT_(a, b)
#define PES17_STR_(x) #x
#define PES17_STR(x) PES17_STR_(x)
#define GUEST_FUNC(name) PES17_CAT(sub_, name)          // the recompiled function
#define GUEST_ORIG(name) PES17_CAT(__imp__sub_, name)   // the original, once the function is hooked
#define GUEST_ADDR(name) PES17_CAT(0x, name)            // its guest address
#define GUEST_NAME(name) "sub_" PES17_STR(name)         // its name, for a log line
#define GUEST_HOOK(name) PPC_FUNC_IMPL(GUEST_ORIG(name)); PPC_FUNC(GUEST_FUNC(name))
