/* One Y2 slot, one native writer. SPDX-License-Identifier: GPL-2.0-or-later */
#include "y2_card.h"
#include <ctype.h>
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <stdio.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

#ifndef Y2_MOUNTS
#define Y2_MOUNTS "/proc/self/mountinfo"
#define Y2_SYS "/sys/dev/block"
#endif

/* Android exposes a FUSE view as sdcard1. Identify the underlying vold
 * mount by major:minor. A partition's device attributes live one level up. */
static int raw_mount(char *dev)
{
    FILE *fp = fopen(Y2_MOUNTS, "r");
    if (!fp)
        return 0;
    int found = 0, id;
    unsigned major_num, minor_num;
    char line[512], mount[128];
    while (fgets(line, sizeof(line), fp)) {
        if (sscanf(line, "%d %*d %u:%u %*s %127s", &id, &major_num,
                   &minor_num, mount) != 4 || strcmp(mount, "/mnt/media_rw/sdcard1"))
            continue;
        if (found) {
            found = 0;
            break;
        }
        found = id;
        snprintf(dev, 96, Y2_SYS "/%u:%u", major_num, minor_num);
    }
    if (ferror(fp))
        found = 0;
    fclose(fp);
    return found;
}

static bool read_line(const char *path, char *buf, size_t size)
{
    FILE *fp = fopen(path, "r");
    if (!fp)
        return false;
    size_t n = fread(buf, 1, size, fp);
    bool ok = !ferror(fp) && n && n < size && !memchr(buf, 0, n);
    fclose(fp);
    if (ok)
        buf[n - (buf[n-1] == '\n')] = 0;
    return ok;
}

static int identify(char out[33])
{
    char dev[96], path[128], value[48];
    int id = raw_mount(dev);
    out[0] = 0;
    if (!id)
        return 0;
    snprintf(path, sizeof(path), "%s/partition", dev);
    const char *parent = access(path, F_OK) == 0 ? "/.." : "";
    snprintf(path, sizeof(path), "%s%s/device/type", dev, parent);
    if (!read_line(path, value, sizeof(value)) || strcmp(value, "SD"))
        return id;
    snprintf(path, sizeof(path), "%s%s/device/cid", dev, parent);
    if (!read_line(path, value, sizeof(value)) || strlen(value) != 32)
        return id;
    for (int i = 0; i < 32; ++i) {
        if (!isxdigit((unsigned char)value[i]))
            return id;
        value[i] = tolower((unsigned char)value[i]);
    }
    if (strspn(value, "0") != 32 && strspn(value, "f") != 32)
        memcpy(out, value, 33);
    return id;
}

bool y2_card_id(char out[33])
{
    return identify(out) && out[0];
}

static pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;
static struct y2_status state;
static bool busy, manual, updating, known;
static unsigned readers;
static char root[128];
static void (*wake)(void), (*refresh)(void);
static int64_t running; /* worker owned */

void y2_card_listen(void (*worker)(void), void (*ui)(void))
{
    pthread_mutex_lock(&lock);
    wake = worker;
    refresh = ui;
    pthread_mutex_unlock(&lock);
}

void y2_card_mount(int64_t generation, bool mounted, const char *files)
{
    pthread_mutex_lock(&lock);
    if (generation <= state.mount) {
        pthread_mutex_unlock(&lock);
        return;
    }
    state.mount = generation;
    known = manual = updating = false;
    int n = snprintf(root, sizeof(root), "%s/y2-db", files);
    state.phase = mounted && files[0] == '/' && n > 0 && n < (int)sizeof(root)
                ? Y2_CHECKING : Y2_ABSENT;
    void (*signal)(void) = wake;
    pthread_mutex_unlock(&lock);
    if (signal)
        signal();
}

enum y2_phase y2_card_state(struct y2_status *out)
{
    pthread_mutex_lock(&lock);
    if (out)
        *out = state;
    enum y2_phase phase = state.phase;
    pthread_mutex_unlock(&lock);
    return phase;
}

unsigned y2_card_ready(void)
{
    struct y2_status s;
    return y2_card_state(&s) == Y2_READY ? s.attempt : 0;
}

/* A search or playback callback that already owns an index may finish.
 * No later scan can replace the backing files until its last user leaves. */
bool y2_card_enter(unsigned attempt)
{
    pthread_mutex_lock(&lock);
    bool ok = state.phase == Y2_READY && attempt == state.attempt;
    if (ok)
        readers++;
    pthread_mutex_unlock(&lock);
    return ok;
}

void y2_card_leave(void)
{
    pthread_mutex_lock(&lock);
    void (*signal)(void) = !--readers && state.phase == Y2_CHECKING ? wake : NULL;
    pthread_mutex_unlock(&lock);
    if (signal)
        signal();
}

bool y2_card_busy(void)
{
    pthread_mutex_lock(&lock);
    bool result = busy;
    pthread_mutex_unlock(&lock);
    return result;
}

bool y2_card_prompt(void)
{
    pthread_mutex_lock(&lock);
    bool result = state.phase == Y2_NEW || (state.phase == Y2_FAILED && !known);
    pthread_mutex_unlock(&lock);
    return result;
}

bool y2_card_show(void)
{
    pthread_mutex_lock(&lock);
    bool scanning = state.phase == Y2_SCANNING || state.phase == Y2_INDEXING;
    if (scanning)
        state.reopen++;
    void (*notify)(void) = refresh;
    pthread_mutex_unlock(&lock);
    if (scanning && notify)
        notify();
    return scanning;
}

bool y2_card_request(int64_t generation, bool update)
{
    pthread_mutex_lock(&lock);
    bool accept = generation == state.mount && (state.phase == Y2_READY ||
                  (!update && (state.phase == Y2_NEW || state.phase == Y2_FAILED)));
    if (accept) {
        manual = true;
        updating = update;
        state.phase = Y2_CHECKING;
    }
    void (*signal)(void) = wake;
    pthread_mutex_unlock(&lock);
    if (accept && signal)
        signal();
    return accept;
}

bool y2_card_cancelled(void)
{
    pthread_mutex_lock(&lock);
    bool cancel = running != state.mount;
    pthread_mutex_unlock(&lock);
    return cancel;
}

void y2_card_progress(int tracks, int step, int maximum)
{
    pthread_mutex_lock(&lock);
    if (running == state.mount) {
        state.phase = step ? Y2_INDEXING : Y2_SCANNING;
        state.tracks = tracks;
        state.step = step;
        state.maximum = maximum;
    }
    pthread_mutex_unlock(&lock);
}

static bool directory(const char *path)
{
    return mkdir(path, 0700) == 0 || errno == EEXIST;
}

/* Slots are private, flat and contain only this worker's database files. */
static bool clean(const char *path, bool flush)
{
    DIR *d = opendir(path);
    if (!d)
        return !flush && errno == ENOENT;
    bool ok = true;
    for (;;) {
        errno = 0;
        struct dirent *entry = readdir(d);
        if (!entry) {
            ok = !errno;
            break;
        }
        if (!strcmp(entry->d_name, ".") || !strcmp(entry->d_name, ".."))
            continue;
        char file[512];
        snprintf(file, sizeof(file), "%s/%s", path, entry->d_name);
        if (flush) {
            int fd = open(file, O_RDWR);
            ok = fd >= 0 && fsync(fd) == 0;
            if (fd >= 0)
                close(fd);
        } else
            ok = unlink(file) == 0;
        if (!ok)
            break;
    }
    closedir(d);
    return ok;
}

static bool sync_directory(const char *path)
{
    int fd = open(path, O_DIRECTORY | O_RDONLY);
    if (fd < 0)
        return false;
    bool ok = fsync(fd) == 0;
    return close(fd) == 0 && ok;
}

/* Only a missing record permits first use. Never guess which slot we can
 * overwrite after a read error, an unknown version or a torn record. */
static bool read_record(const char *file, int *slot)
{
    int fd = open(file, O_RDONLY);
    if (fd < 0)
        return errno == ENOENT;
    char buf[6];
    ssize_t n = read(fd, buf, sizeof(buf));
    if (close(fd) != 0 || n != 5)
        return false;
    if (!memcmp(buf, "v1:0\n", 5))
        *slot = 0;
    else if (!memcmp(buf, "v1:1\n", 5))
        *slot = 1;
    else
        return false;
    return true;
}

static bool record(const char *file, int slot)
{
    int fd = open(file, O_CREAT | O_WRONLY | O_TRUNC, 0600);
    if (fd < 0)
        return false;
    bool ok = write(fd, slot ? "v1:1\n" : "v1:0\n", 5) == 5 && fsync(fd) == 0;
    return close(fd) == 0 && ok;
}

void y2_card_work(bool (*build)(const char *, const char *, bool))
{
    char base[sizeof(root)], cid[33], check[33], folder[168];
    char marker[192], tmp[192], dest[192], old[192];
    /* Owned by the single worker, set on first observation of a generation. */
    static char observed_cid[33];
    static int observed_mount;
    pthread_mutex_lock(&lock);
    if (state.phase != Y2_CHECKING || busy || readers) {
        pthread_mutex_unlock(&lock);
        return;
    }
    busy = true;
    running = state.mount;
    bool requested = manual, update = updating;
    memcpy(base, root, sizeof(base));
    void (*notify)(void) = refresh;
    pthread_mutex_unlock(&lock);

    int mount = identify(cid);
    if (!requested) {
        observed_mount = mount;
        strcpy(observed_cid, cid);
    }
    /* A prompt for an unidentified mount can only build a disposable index,
     * even if a later probe happens to obtain a CID. */
    if (!*observed_cid)
        cid[0] = 0;
    bool valid = mount == observed_mount && !strcmp(cid, observed_cid);
    snprintf(folder, sizeof(folder), "%s/%s", base, *cid ? cid : "anonymous");
    snprintf(marker, sizeof(marker), "%s/current", folder);
    snprintf(tmp, sizeof(tmp), "%s/pending", folder);
    int active = -1;
    valid = valid && (!*cid || read_record(marker, &active));
    pthread_mutex_lock(&lock);
    if (running != state.mount) {
        busy = false;
        pthread_mutex_unlock(&lock);
        return;
    }
    if (!valid || (known && active < 0)) {
        state.attempt++;
        state.phase = Y2_FAILED;
        busy = false;
        pthread_mutex_unlock(&lock);
        if (notify)
            notify();
        return;
    }
    known = active >= 0;
    if (!known && !requested) {
        state.phase = Y2_NEW;
        busy = false;
        pthread_mutex_unlock(&lock);
        return;
    }
    state.attempt++;
    state.tracks = state.step = state.maximum = state.reopen = 0;
    state.phase = Y2_SCANNING;
    pthread_mutex_unlock(&lock);
    if (notify)
        notify();

    int slot = active == 0;
    snprintf(dest, sizeof(dest), "%s/%d", folder, slot);
    snprintf(old, sizeof(old), "%s/%d", folder, !slot);
    bool ok = directory(base) && directory(folder) && directory(dest) &&
              sync_directory(base) && sync_directory(folder) &&
              clean(dest, false) && !y2_card_cancelled() &&
              build(dest, active >= 0 ? old : NULL, update) &&
              clean(dest, true) && sync_directory(dest) &&
              (!*cid || record(tmp, slot)) &&
              !y2_card_cancelled() && access(Y2_CARD_ROOT, R_OK) == 0 &&
              identify(check) == mount && (!*cid || !strcmp(cid, check));

    /* Serialize the one publication rename with eject. No scans or fsyncs
     * run under this lock. An uncommitted slot is never selected on boot. */
    pthread_mutex_lock(&lock);
    ok = ok && running == state.mount && (!*cid || rename(tmp, marker) == 0);
    if (running == state.mount) {
        if (ok && *cid)
            known = true;
        state.phase = ok ? Y2_READY : Y2_FAILED;
    }
    pthread_mutex_unlock(&lock);
    if (notify)
        notify();
    if (!ok) {
        unlink(tmp);
        clean(dest, false);
    } else if (!*cid || sync_directory(folder)) {
        /* If the rename cannot be flushed, retain both complete slots. */
        clean(old, false);
    }
    pthread_mutex_lock(&lock);
    busy = false;
    pthread_mutex_unlock(&lock);
}
