// SPDX-License-Identifier: GPL-3.0-or-later

// IpaBox zero-copy display link protocol (matches gpu-host's DisplayOut packet layout
// with an isolated abstract socket name so IpaBox never collides with iDroid).
#pragma once
#include <stdint.h>

#define IPABOX_DISPLAY_LINK_NAME "ipabox-display"

enum {
  kDisplayBuffer = 0x46424449,    // 'IDBF'
  kDisplayFrame = 0x52464449,     // 'IDFR'
  kDisplayReleased = 0x4c524449,  // 'IDRL'
  kDisplayShowing = 0x48534449,   // 'IDSH'
};

enum {
  kDisplayAcquireFence = 1u << 0,
  kDisplayReleaseFences = 1u << 1,
  kDisplayReleaseFence = 1u << 0,
};

enum { kDisplayVersion = 1 };

struct DisplayPacket {
  uint32_t magic;
  uint32_t a, b, c, d;
};
