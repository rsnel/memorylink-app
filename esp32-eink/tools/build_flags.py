# PlatformIO pre-script (all environments).
#
# - MEMORYLINK_HAS_CONFIG: src/config.h exists (a custom build with its own
#   settings). Checked here because __has_include("config.h") also finds
#   unrelated config.h files in the ESP8266 core.
# - ESP8266: lets src/splash_esp8266.S find data/*.bin with .incbin (the
#   assembler searches its -I directories).
import os

Import("env")  # noqa: F821 (provided by PlatformIO)

project = env.subst("$PROJECT_DIR")  # noqa: F821
if os.path.isfile(os.path.join(project, "src", "config.h")):
    env.Append(CPPDEFINES=[("MEMORYLINK_HAS_CONFIG", 1)])  # noqa: F821
env.Append(ASFLAGS=["-I", project], ASPPFLAGS=["-I", project], CCFLAGS=["-Wa,-I" + project])  # noqa: F821

# The CA certificate in config.h: one the frame can't read stops the build
# (tools/check_cert.py; run it by hand to see the details).
if os.path.isfile(os.path.join(project, "src", "config.h")):
    import sys
    sys.path.insert(0, os.path.join(project, "tools"))
    import check_cert

    if check_cert.main(os.path.join(project, "src", "config.h")) != 0:
        print("Fix SERVER_CA_CERT in src/config.h (or set it to nullptr).")
        env.Exit(1)  # noqa: F821
