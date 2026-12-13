// SPDX-License-Identifier: GPL-3.0-or-later

#include "../bundle/ipad_home_layout.h"

#include <assert.h>
#include <stddef.h>
#include <stdio.h>

static void checkLayout(IPadHomeSize page, IPadHomeInsets container, bool withWidgets) {
    const IPadHomeSize icon = {68, 68};
    const double caption = 17;
    const IPadHomeWidget widgets[] = {{{2, 1}, {260, 120}}, {{2, 2}, {260, 260}}};
    unsigned count = withWidgets ? sizeof widgets / sizeof *widgets : 0;
    IPadHomeGrid grid = iPadHomeGrid(page.width > page.height, withWidgets);
    IPadHomeInsets fitted;
    assert(iPadHomeFitInsets(page, container, grid, icon, caption, widgets, count, &fitted));
    double x = (page.width - fitted.left - fitted.right - icon.width) / (grid.columns - 1);
    double y = (page.height - fitted.top - fitted.bottom - icon.height) / (grid.rows - 1);
    assert(fabs(x - y) < 0.001);
    assert(x <= 140.001);
    if (withWidgets) assert(x >= 134);
    IPadHomeInsets edges = iPadHomeOverhang(icon, caption, widgets, count, x);
    double left = fitted.left + icon.width / 2 - edges.left - container.left;
    double right = fitted.right + icon.width / 2 - edges.right - container.right;
    double top = fitted.top + icon.height / 2 - edges.top - container.top;
    double bottom = fitted.bottom + icon.height / 2 - edges.bottom - container.bottom;
    assert(left >= -0.001 && right >= -0.001 && top >= -0.001 && bottom >= -0.001);
    assert(fabs(left - right) < 0.001);
    assert(fabs(top - bottom) < 0.001);
}

static void checkReference(void) {
    const IPadHomeSize page = {1133, 744};
    const IPadHomeInsets container = {24, 0, 144.5, 0};
    const IPadHomeWidget widgets[] = {{{1, 1}, {120, 120}}, {{2, 2}, {260, 260}}};
    IPadHomeInsets fitted;
    assert(iPadHomeFitInsets(page, container, iPadHomeGrid(true, true),
                            (IPadHomeSize){68, 68}, 17, widgets, 2, &fitted));
    // Visible small-widget edge, measured at about x=156.5 and y=41.5 on the reference iPad.
    assert(fabs(fitted.left + 34 - 60 - 156.5) < 2);
    assert(fabs(fitted.top + 34 - 60 - 41.5) < 2);
    IPadHomeInsets smallOnly;
    assert(iPadHomeFitInsets(page, container, iPadHomeGrid(true, true),
                            (IPadHomeSize){68, 68}, 17, widgets, 1, &smallOnly));
    assert(fabs(smallOnly.top - fitted.top) < 0.001);
    assert(fabs(smallOnly.left - fitted.left) < 0.001);
}

int main(void) {
    IPadHomeGrid wide = iPadHomeGrid(true, false);
    IPadHomeGrid wideWidgets = iPadHomeGrid(true, true);
    IPadHomeGrid tall = iPadHomeGrid(false, false);
    IPadHomeGrid tallWidgets = iPadHomeGrid(false, true);
    assert(wide.columns == 6 && wide.rows == 5);
    assert(wideWidgets.columns == 6 && wideWidgets.rows == 4);
    assert(tall.columns == 5 && tall.rows == 6);
    assert(tallWidgets.columns == 4 && tallWidgets.rows == 6);
    assert(!iPadHomeUsesAdaptiveLayout((IPadHomeSize){1133, 744}));
    assert(!iPadHomeUsesAdaptiveLayout((IPadHomeSize){744, 1133}));
    assert(!iPadHomeUsesAdaptiveLayout((IPadHomeSize){700, 550}));
    assert(!iPadHomeUsesAdaptiveLayout((IPadHomeSize){INFINITY, 900}));
    assert(iPadHomeUsesAdaptiveLayout((IPadHomeSize){906, 1088}));
    assert(iPadHomeUsesAdaptiveLayout((IPadHomeSize){1600, 900}));
    const IPadHomeSize panels[] = {
        {1088, 906}, {906, 1088}, {1200, 900}, {900, 1200},
        {1600, 1000}, {1000, 1600}, {1600, 900}, {900, 1600}, {2100, 900},
    };
    for (size_t i = 0; i < sizeof panels / sizeof panels[0]; ++i) {
        double footer = panels[i].height > panels[i].width ? 180 : 147;
        checkLayout(panels[i], (IPadHomeInsets){32, 10, footer, 24}, false);
        checkLayout(panels[i], (IPadHomeInsets){32, 10, footer, 24}, true);
    }
    IPadHomeInsets fitted;
    IPadHomeWidget widget = {{2, 2}, {260, 260}};
    assert(!iPadHomeFitInsets((IPadHomeSize){760, 640}, (IPadHomeInsets){32, 0, 147, 0},
                            iPadHomeGrid(true, true), (IPadHomeSize){68, 68}, 17,
                            &widget, 1, &fitted));
    checkReference();
    puts("iPad Home grid geometry passed");
    return 0;
}
