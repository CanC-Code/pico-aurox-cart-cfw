cmake_minimum_required(VERSION 3.17)

if(NOT DEFINED PICO_SDK_PATH AND DEFINED ENV{PICO_SDK_PATH})
  set(PICO_SDK_PATH "$ENV{PICO_SDK_PATH}")
endif()
if(NOT DEFINED PICO_SDK_PATH AND EXISTS "${CMAKE_CURRENT_SOURCE_DIR}/../pico-sdk/external/pico_sdk_import.cmake")
  set(PICO_SDK_PATH "${CMAKE_CURRENT_SOURCE_DIR}/../pico-sdk")
endif()
if(NOT DEFINED PICO_SDK_PATH)
  message(FATAL_ERROR "PICO_SDK_PATH must be set")
endif()

include(${PICO_SDK_PATH}/external/pico_sdk_import.cmake)

project(pico_aurox_cart_cfw C CXX ASM)
set(CMAKE_C_STANDARD 11)
set(CMAKE_CXX_STANDARD 17)

pico_sdk_init()

add_executable(pico_aurox_cart_cfw
  src/main.c
  src/usb_descriptors.c
  src/protocol_handler.c
  src/bus_n64.c
)

target_include_directories(pico_aurox_cart_cfw PRIVATE
  src
  ${CMAKE_CURRENT_SOURCE_DIR}/../shared/include
)

target_compile_definitions(pico_aurox_cart_cfw PRIVATE
  PICO_DEFAULT_LED_PIN=26
  CFG_TUSB_MCU=OPT_MCU_RP2040
  CFG_TUSB_OS=OPT_OS_PICO
  CFG_TUD_ENABLED=1
  CFG_TUD_VENDOR=1
  CFG_TUSB_RHPORT0_MODE=OPT_MODE_DEVICE
  CFG_TUD_MSC=0
  CFG_TUD_CDC=0
)

target_link_libraries(pico_aurox_cart_cfw PRIVATE
  pico_stdlib
  hardware_gpio
  hardware_pwm
  hardware_pio
  pico_bootrom
  tinyusb_device
  tinyusb_board
)

pico_generate_pio_header(pico_aurox_cart_cfw ${CMAKE_CURRENT_LIST_DIR}/src/joybus.pio)

pico_add_extra_outputs(pico_aurox_cart_cfw)
