package com.auroxaddon.app;

import android.os.ParcelFileDescriptor;

interface IUsbBridgeService {
  ParcelFileDescriptor openUsbDevice(String devicePath);
  void destroy();
}
