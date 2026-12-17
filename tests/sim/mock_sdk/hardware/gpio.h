#pragma once
#include <stdbool.h>
#include <stdint.h>
#include "pico/time.h"

#define GPIO_IN  0u
#define GPIO_OUT 1u

void gpio_init(unsigned int gpio);
void gpio_set_dir(unsigned int gpio, bool out);
void gpio_put(unsigned int gpio, bool value);
void gpio_pull_up(unsigned int gpio);
void gpio_disable_pulls(unsigned int gpio);
void gpio_put_masked(uint32_t mask, uint32_t value);
void gpio_set_dir_masked(uint32_t mask, uint32_t dir_mask);
bool gpio_get(unsigned int gpio);
uint32_t gpio_get_all(void);

enum { GPIO_FUNC_PWM = 4 };
static inline void gpio_set_function(unsigned int gpio, unsigned int fn) { (void)gpio; (void)fn; }
