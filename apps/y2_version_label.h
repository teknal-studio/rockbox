#ifndef Y2_VERSION_LABEL_H
#define Y2_VERSION_LABEL_H

static inline const char *y2_version_label(const char *version)
{
    return version && *version ? version : "Version unknown";
}

#endif
