#ifndef Y2_VOLUME_H
#define Y2_VOLUME_H

#include <stdbool.h>

/* Inverse of Y2Volume.nativeValue, rounded to the nearest position. */
static inline int y2_position(int volume)
{
    if (volume <= -99) return 0;
    if (volume >= 0) return 20;
    return ((volume + 99) * 20 + 49) / 99;
}

static inline int y2_adjust(int volume, int steps)
{
    int n = y2_position(volume) + steps;
    if (n <= 0) return -99;
    if (n >= 20) return 0;
    return -99 + (99 * n + 10) / 20;
}

/* Compare encoded levels so every selectable position remains reachable
 * when the configured ceiling is exactly its rounded native value. */
static inline int y2_limit_position(int limit)
{
    int n = y2_position(limit);
    return n > 0 && y2_adjust(-99, n) > limit ? n - 1 : n;
}

static inline int y2_fill(int volume, int interior)
{
    return (y2_position(volume) * interior + 10) / 20;
}

static inline bool y2_empty(int volume)
{
    return y2_position(volume) == 0;
}

static inline bool y2_apply(int event, int *volume, int *last, int tick)
{
    /* Initial synchronization is offset by -1000 in Y2VolumePort. */
    if (event >= -1099 && event <= -1000)
    {
        *volume = event + 1000;
        *last = 0;
        return false;
    }
    if (event < -99 || event > 0 || event == *volume)
        return false;
    *volume = event;
    *last = tick;
    return true;
}

#endif
