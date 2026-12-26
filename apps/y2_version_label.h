#ifndef Y2_VERSION_LABEL_H
#define Y2_VERSION_LABEL_H

static inline const char *y2_version_label(const char *version)
{
    return version && *version ? version : "Version unknown";
}

/* Keep at least one menu row usable even on a tiny custom viewport. */
static inline int y2_label_height(int available, int font_height)
{
    return available >= 2 * font_height ? font_height : 0;
}

static inline int y2_label_x(int width, int text_width)
{
    return text_width < width ? width - text_width : 0;
}

#endif
