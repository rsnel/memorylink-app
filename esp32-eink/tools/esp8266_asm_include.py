# PlatformIO pre-script for the ESP8266 build: lets src/splash_esp8266.S
# find data/*.bin with .incbin (the assembler searches its -I directories).
Import("env")  # noqa: F821 (provided by PlatformIO)

project = env.subst("$PROJECT_DIR")  # noqa: F821
env.Append(ASFLAGS=["-I", project], ASPPFLAGS=["-I", project], CCFLAGS=["-Wa,-I" + project])  # noqa: F821
