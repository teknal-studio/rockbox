/* SPDX-License-Identifier: GPL-2.0-or-later
 * Included by tagcache.c to keep the binary index layout private there.
 * Both slots are local, native-endian databases made by this player.
 */
struct y2_stats {
    char *path;
    int32_t playcount, rating, playtime, lastplayed, elapsed, offset;
};

static int y2_compare_path(const void *a, const void *b)
{
    return strcmp(((const struct y2_stats *)a)->path,
                  ((const struct y2_stats *)b)->path);
}

static bool y2_filename(int fd, const struct index_entry *idx, char *buf)
{
    struct tagfile_entry entry;
    int pos = idx->tag_seek[tag_filename];
    return pos >= (int)sizeof(struct tagcache_header) &&
           lseek(fd, pos, SEEK_SET) == pos &&
           read_tagfile_entry(fd, &entry) == sizeof(entry) &&
           entry.tag_length > 0 && entry.tag_length <= TAGCACHE_BUFSZ &&
           read(fd, buf, entry.tag_length) == entry.tag_length &&
           buf[entry.tag_length-1] == 0;
}

static bool y2_history(const char *previous)
{
    if (!previous || !total_entry_count)
        return true;

    char name[TAGCACHE_BUFSZ];
    struct master_header hdr, fresh;
    struct tagcache_header tags;
    struct index_entry idx;
    struct y2_stats *rows = NULL;
    int used = 0;
    bool ok = false;
    int master = open_pathfmt(name, sizeof(name), O_RDONLY, "%s/%s",
                              previous, TAGCACHE_FILE_MASTER);
    int paths = open_pathfmt(name, sizeof(name), O_RDONLY, "%s/" TAGCACHE_FILE_INDEX,
                             previous, tag_filename);
    if (master < 0 || paths < 0 || read_master_header(master, &hdr) != sizeof(hdr) ||
        hdr.tch.magic != TAGCACHE_MAGIC || hdr.dirty || hdr.tch.entry_count < 0 ||
        read_tagcache_header(paths, &tags) != sizeof(tags) ||
        tags.magic != TAGCACHE_MAGIC || tags.entry_count != hdr.tch.entry_count ||
        ffilesize(master) != (off_t)(sizeof(hdr) + (int64_t)hdr.tch.entry_count * sizeof(idx)))
        goto done;

    /* Only tracks with user data need a path in memory. */
    for (int i = 0; i < hdr.tch.entry_count; ++i) {
        if (USR_CANCEL || read_index_entries(master, &idx, 1) != sizeof(idx))
            goto done;
        const int32_t *t = idx.tag_seek;
        if ((idx.flag & FLAG_DELETED) ||
            !(t[tag_playcount] || t[tag_rating] || t[tag_playtime] ||
              t[tag_lastplayed] || t[tag_lastelapsed] || t[tag_lastoffset]))
            continue;
        if (!y2_filename(paths, &idx, name))
            goto done;
        if (!(used % 128)) {
            struct y2_stats *more = realloc(rows, (used + 128) * sizeof(*rows));
            if (!more)
                goto done;
            rows = more;
        }
        char *copy = malloc(strlen(name)+1);
        if (!copy)
            goto done;
        rows[used++] = (struct y2_stats) {
            strcpy(copy, name), t[tag_playcount], t[tag_rating], t[tag_playtime],
            t[tag_lastplayed], t[tag_lastelapsed], t[tag_lastoffset]
        };
    }
    if (!used) {
        ok = true;
        goto done;
    }
    close(paths);
    close(master);
    qsort(rows, used, sizeof(*rows), y2_compare_path);
    paths = open_tag_fd(&tags, tag_filename, false);
    master = open_master_fd(&fresh, true);
    if (paths < 0 || master < 0)
        goto done;

    for (int i = 0; i < total_entry_count; ++i) {
        if (USR_CANCEL || read_index_entries(master, &idx, 1) != sizeof(idx) ||
            !y2_filename(paths, &idx, name))
            goto done;
        int lo = 0, hi = used;
        while (lo < hi) {
            int mid = lo + (hi - lo)/2;
            if (strcmp(rows[mid].path, name) < 0)
                lo = mid + 1;
            else
                hi = mid;
        }
        if (lo == used || strcmp(rows[lo].path, name))
            continue;
        idx.tag_seek[tag_playcount] = rows[lo].playcount;
        idx.tag_seek[tag_rating] = rows[lo].rating;
        idx.tag_seek[tag_playtime] = rows[lo].playtime;
        idx.tag_seek[tag_lastplayed] = rows[lo].lastplayed;
        idx.tag_seek[tag_lastelapsed] = rows[lo].elapsed;
        idx.tag_seek[tag_lastoffset] = rows[lo].offset;
        idx.flag |= FLAG_DIRTYNUM;
        if (lseek(master, -(off_t)sizeof(idx), SEEK_CUR) < 0 ||
            write_index_entries(master, &idx, 1) != sizeof(idx))
            goto done;
    }
    fresh.serial = hdr.serial;
    ok = lseek(master, 0, SEEK_SET) == 0 &&
         write_master_header(master, &fresh) == sizeof(fresh);
done:
    if (paths >= 0) close(paths);
    if (master >= 0) close(master);
    while (used)
        free(rows[--used].path);
    free(rows);
    return ok;
}
