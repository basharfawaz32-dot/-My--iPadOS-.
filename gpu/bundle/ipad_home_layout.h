// SPDX-License-Identifier: GPL-3.0-or-later
#ifndef IDROID_IPAD_HOME_LAYOUT_H
#define IDROID_IPAD_HOME_LAYOUT_H

#include <math.h>
#include <stdbool.h>

typedef struct {
    double top, left, bottom, right;
} IPadHomeInsets;

typedef struct {
    unsigned columns, rows;
} IPadHomeGrid;

typedef struct {
    double width, height;
} IPadHomeSize;

typedef struct {
    IPadHomeGrid span;
    IPadHomeSize size;
} IPadHomeWidget;

static inline IPadHomeGrid iPadHomeGrid(bool wide, bool widgets) {
    if (wide) return (IPadHomeGrid){6, widgets ? 4 : 5};
    return (IPadHomeGrid){widgets ? 4 : 5, 6};
}

static inline bool iPadHomeUsesAdaptiveLayout(IPadHomeSize page) {
    double shortSide = fmin(page.width, page.height);
    const double nativeAspect = 2266.0 / 1488.0;
    return shortSide >= 600 && isfinite(page.width) && isfinite(page.height) &&
           fabs(fmax(page.width, page.height) / shortSide / nativeAspect - 1) > 0.02;
}

// How far the artwork may extend past the outermost cell centers. SpringBoard centers
// a widget on its spanned cells, and its native family size can exceed the icon size.
static inline IPadHomeInsets iPadHomeOverhang(IPadHomeSize icon, double caption,
                                              const IPadHomeWidget *widgets, unsigned count,
                                              double pitch) {
    double x = icon.width / 2, y = icon.height / 2;
    for (unsigned i = 0; i < count; ++i) {
        const IPadHomeWidget *w = &widgets[i];
        x = fmax(x, (w->size.width - (w->span.columns - 1) * pitch) / 2);
        y = fmax(y, (w->size.height - (w->span.rows - 1) * pitch) / 2);
    }
    return (IPadHomeInsets){y, x, fmax(y, icon.height / 2 + caption), x};
}

static inline bool iPadHomeFitInsets(IPadHomeSize page, IPadHomeInsets container,
                                    IPadHomeGrid grid, IPadHomeSize icon, double caption,
                                    const IPadHomeWidget *widgets, unsigned count,
                                    IPadHomeInsets *insets) {
    if (grid.columns < 2 || grid.rows < 2 || !(icon.width > 0 && icon.height > 0)) return false;
    double minPitch = fmax(icon.width, icon.height + caption);
    for (unsigned i = 0; i < count; ++i) {
        const IPadHomeWidget *w = &widgets[i];
        if (!w->span.columns || !w->span.rows || w->span.columns > grid.columns ||
            w->span.rows > grid.rows) return false;
        minPitch = fmax(minPitch, fmax(w->size.width / w->span.columns, w->size.height / w->span.rows));
    }
    minPitch += fmin(icon.width, icon.height) * 0.07;
    // The native iPad mini uses about 140 pt between centers with 68 pt app icons.
    double lo = minPitch, hi = fmax(minPitch, fmax(icon.width, icon.height) * (140.0 / 68.0));
    double width = page.width - container.left - container.right;
    double height = page.height - container.top - container.bottom;
    unsigned columns = grid.columns - 1, rows = grid.rows - 1;
    IPadHomeInsets edge = iPadHomeOverhang(icon, caption, widgets, count, lo);
    if (!(columns * lo + edge.left + edge.right <= width &&
          rows * lo + edge.top + edge.bottom <= height)) return false;

    // Fit a single pitch to both axes, leaving icon and widget image sizes to SpringBoard.
    edge = iPadHomeOverhang(icon, caption, widgets, count, hi);
    if (columns * hi + edge.left + edge.right <= width &&
        rows * hi + edge.top + edge.bottom <= height) {
        lo = hi;
    } else {
        while (hi - lo > 0.01) {
            double pitch = (hi + lo) / 2;
            edge = iPadHomeOverhang(icon, caption, widgets, count, pitch);
            if (columns * pitch + edge.left + edge.right <= width &&
                rows * pitch + edge.top + edge.bottom <= height) lo = pitch;
            else hi = pitch;
        }
        edge = iPadHomeOverhang(icon, caption, widgets, count, lo);
    }

    double spareX = (width - columns * lo - edge.left - edge.right) / 2;
    double spareY = (height - rows * lo - edge.top - edge.bottom) / 2;
    *insets = (IPadHomeInsets){
        container.top + spareY + edge.top - icon.height / 2,
        container.left + spareX + edge.left - icon.width / 2,
        container.bottom + spareY + edge.bottom - icon.height / 2,
        container.right + spareX + edge.right - icon.width / 2,
    };
    return true;
}

#endif
