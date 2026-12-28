#ifndef Y2_MENU_TITLE_H
#define Y2_MENU_TITLE_H

#include <string.h>
#include "utf8proc.h"
#ifdef ROCKBOX
#include "file.h"
#else
#include <fcntl.h>
#include <unistd.h>
#endif

#define Y2_DEFAULT_TITLE "Y2-DJ"
#define Y2_TITLE_SIZE 80

/* The installer replaces a fixed record in system.img, never config.cfg.
 * Leave the default in place until the entire record has been validated. */
static inline void y2_load_menu_title(const char *path, unsigned char out[Y2_TITLE_SIZE])
{
    memcpy(out, Y2_DEFAULT_TITLE, sizeof(Y2_DEFAULT_TITLE));
    int fd = open(path, O_RDONLY);
    if (fd < 0)
        return;

    unsigned char record[Y2_TITLE_SIZE + 1]; /* one extra byte detects overflow */
    size_t used = 0;
    ssize_t n;
    do
    {
        n = read(fd, record + used, sizeof(record) - used);
        if (n > 0)
            used += n;
    }
    while (n > 0 && used < sizeof(record));
    close(fd);
    if (n < 0 || used != Y2_TITLE_SIZE || record[used - 1] != '\n')
        return;

    /* Trim Unicode space separators at the edges, keeping interior spaces. */
    size_t first = 0, end = 0;
    for (size_t pos = 0; pos < used - 1; )
    {
        utf8proc_int32_t cp;
        utf8proc_ssize_t len = utf8proc_iterate(record + pos, used - 1 - pos, &cp);
        if (len <= 0 || cp == 0xfeff)
            return;
        utf8proc_category_t category = utf8proc_category(cp);
        if (category == UTF8PROC_CATEGORY_CC || category == UTF8PROC_CATEGORY_ZL ||
            category == UTF8PROC_CATEGORY_ZP)
            return;
        if (category != UTF8PROC_CATEGORY_ZS)
        {
            if (end == 0)
                first = pos;
            end = pos + len;
        }
        pos += len;
    }
    if (end > first)
    {
        memcpy(out, record + first, end - first);
        out[end - first] = '\0';
    }
}

#endif
