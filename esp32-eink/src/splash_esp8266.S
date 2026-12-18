/* The splash images in flash for the ESP8266 (on the ESP32 PlatformIO's
   embed_files does this). They go in .irom0.text, the flash the CPU can
   read directly (32 bits at a time: main.cpp reads them with
   pgm_read_byte). The symbol names are the ones embed_files makes. */
#ifdef ESP8266
    .section .irom0.text
    .balign 4
    .global _binary_data_splash_portrait_bin_start
_binary_data_splash_portrait_bin_start:
    .incbin "data/splash_portrait.bin"
    .balign 4
    .global _binary_data_splash_landscape_bin_start
_binary_data_splash_landscape_bin_start:
    .incbin "data/splash_landscape.bin"
    .balign 4
#endif
