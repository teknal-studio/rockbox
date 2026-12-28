/* Y2 mount and database lifetime. SPDX-License-Identifier: GPL-2.0-or-later */
#ifndef Y2_CARD_H
#define Y2_CARD_H
#include <stdbool.h>
#include <stdint.h>

#ifndef Y2_CARD_ROOT
#define Y2_CARD_ROOT "/storage/sdcard1"
#endif

enum y2_phase { Y2_ABSENT, Y2_CHECKING, Y2_NEW, Y2_SCANNING, Y2_INDEXING,
                Y2_READY, Y2_FAILED };

struct y2_status {
    int64_t mount;
    unsigned attempt;
    enum y2_phase phase;
    int tracks, step, maximum;
    unsigned reopen;
};

bool y2_card_id(char out[33]);
void y2_card_mount(int64_t generation, bool mounted, const char *files);
void y2_card_notify(void);
void y2_card_listen(void (*wake_worker)(void), void (*wake_ui)(void));
enum y2_phase y2_card_state(struct y2_status *out);
unsigned y2_card_ready(void); /* published attempt, or zero */
bool y2_card_busy(void);
bool y2_card_enter(unsigned attempt);
void y2_card_leave(void);
bool y2_card_request(int64_t generation, bool update);
bool y2_card_show(void);
bool y2_card_prompt(void);
void y2_card_confirm(void); /* Android yes/no dialog for the current mount */

/* Only the tagcache thread runs these. */
void y2_card_work(bool (*build)(const char *, const char *, bool));
bool y2_card_cancelled(void);
void y2_card_progress(int tracks, int step, int maximum);
#endif
