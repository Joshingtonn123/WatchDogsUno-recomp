// Game-specific hooks.
//
// This file used to hold the PES 2017 hooks: a fence-poll yield (sub_823F7C38), a
// first-run install-flow skip (sub_82F3CBD0, sub_82F00CE8) and two GPU ring-kick
// waits (sub_823F64B8, sub_8240CD00). They hooked PES's own functions by address,
// and those addresses do not exist in this game, so linking failed with
// "undefined symbol: __imp__sub_823F7C38" and the like.
//
// They are removed rather than ported. The original code is in the upstream project
// (dzakyraf/pes2017-recomp, runtime/pes_hooks.cpp) if you want to find the
// equivalent functions in this game and add similar hooks:
//
//     GUEST_HOOK(<hex address>)
//     {
//         GUEST_ORIG(<hex address>)(ctx, base);
//         // ...
//     }
//
// Addresses belong in title.h (a hook whose address is not defined there is compiled out).
#include <ppc_recomp_shared.h>
#include "title.h"
#include "guest.h"
#include "log.h"
