// The setup page: the frame opens a Wi-Fi network of its own
// ("MemoryLink-xxxx", no password) with a page at http://192.168.4.1 where
// the Wi-Fi network, server, account and panel are filled in. Opened when
// the frame has no settings (a generic firmware on a new frame) or when the
// BOOT button is held at power-on.
#pragma once

#include <Arduino.h>

// The name of the setup network for this frame.
String setupNetworkName(const String& frameId);

// Run the setup page. Saving restarts the frame with the new settings;
// after SETUP_TIMEOUT_MS without saving it returns (cfg unchanged).
void runSetupPortal(const String& frameId);
