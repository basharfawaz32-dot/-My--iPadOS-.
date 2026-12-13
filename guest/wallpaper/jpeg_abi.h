// SPDX-License-Identifier: GPL-3.0-or-later

#pragma once

// Order in the provider-scoped metadata emitted by tools/fwprep/cache.go.
typedef struct {
    unsigned long cvPixelFormat;
    unsigned long cvWidth;
    unsigned long cvHeight;
    unsigned long cvLock;
    unsigned long cvBase;
    unsigned long cvStride;
    unsigned long cvPlaneCount;
    unsigned long cvPlaneBase;
    unsigned long cvPlaneStride;
    unsigned long cvPlaneHeight;
    unsigned long libcMalloc;
    unsigned long cgDeviceRGB;
    unsigned long cgBitmapCreate;
    unsigned long cgBitmapImage;
    unsigned long cfMutableData;
    unsigned long cgDestination;
    unsigned long jpegTypeIdentifier;
    unsigned long cgAddImage;
    unsigned long cgFinalize;
    unsigned long cfDataLength;
    unsigned long cfDataBytes;
    unsigned long cfWriteURL;
    unsigned long cfRelease;
    unsigned long libcFree;
    unsigned long cvUnlock;
} WallpaperJpegAPI;
