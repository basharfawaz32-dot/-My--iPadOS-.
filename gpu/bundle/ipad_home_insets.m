// SPDX-License-Identifier: GPL-3.0-or-later

#import <UIKit/UIKit.h>
#import <objc/runtime.h>

#include "ipad_home_layout.h"
#include <stdlib.h>
#include <string.h>

typedef struct { unsigned short columns, rows; } IPadNativeGridSize;

@protocol IPadHomeList
- (NSString *)iconLocation;
- (NSInteger)layoutOrientation;
- (CGSize)alignmentIconSize;
- (id)model;
- (IPadNativeGridSize)iconGridSizeForClass:(id)family;
- (CGSize)iconImageSizeForGridSizeClass:(id)family;
@end

@protocol IPadHomeIconModel
- (id<NSFastEnumeration>)icons;
@end

@protocol IPadHomeIcon
- (id)gridSizeClass;
@end

@protocol IPadHomeGridConfiguration
@property(nonatomic) NSUInteger numberOfPortraitColumns;
@property(nonatomic) NSUInteger numberOfPortraitRows;
@property(nonatomic) NSUInteger numberOfLandscapeColumns;
@property(nonatomic) NSUInteger numberOfLandscapeRows;
@end

@protocol IPadHomeGridLayout
- (id<IPadHomeGridConfiguration>)layoutConfiguration;
@end

static UIEdgeInsets (*nativeInsets)(UIView *, SEL, NSInteger);
static id (*nativeLayout)(id, SEL, NSString *);
static Class configurationClass;
static Class screenClass;
static Class deviceClass;
static Class rootFolderClass;
static Class pageControlClass;
static char pageControlKey;
static _Thread_local bool fittingInsets;

static BOOL widgetLocation(NSString *location) {
    return [location isEqualToString:@"SBIconLocationRootWithWidgets"] ||
           [location isEqualToString:@"SBIconLocationRootWithWidgetsOnly"];
}

static id homeLayout(id provider, SEL selector, NSString *location) {
    id<IPadHomeGridLayout> layout = nativeLayout(provider, selector, location);
    if ([deviceClass currentDevice].userInterfaceIdiom != UIUserInterfaceIdiomPad) return layout;
    BOOL widgets = widgetLocation(location);
    if ((!widgets && ![location isEqualToString:@"SBIconLocationRoot"]) ||
        ![(id)layout respondsToSelector:@selector(layoutConfiguration)]) return layout;
    id<IPadHomeGridConfiguration> config = [layout layoutConfiguration];
    if (![(id)config isKindOfClass:configurationClass]) return layout;

    // SpringBoard stores counts relative to the panel's native orientation.
    // A host-matched iPad panel can be natively landscape.
#pragma clang diagnostic push
#pragma clang diagnostic ignored "-Wdeprecated-declarations"
    CGSize panel = [screenClass mainScreen].nativeBounds.size;
#pragma clang diagnostic pop
    if (panel.width <= 0 || panel.height <= 0) return layout;
    BOOL nativeWide = panel.width > panel.height;
    IPadHomeGrid upright = iPadHomeGrid(nativeWide, widgets);
    IPadHomeGrid rotated = iPadHomeGrid(!nativeWide, widgets);
    if (config.numberOfPortraitColumns != upright.columns) config.numberOfPortraitColumns = upright.columns;
    if (config.numberOfPortraitRows != upright.rows) config.numberOfPortraitRows = upright.rows;
    if (config.numberOfLandscapeColumns != rotated.columns) config.numberOfLandscapeColumns = rotated.columns;
    if (config.numberOfLandscapeRows != rotated.rows) config.numberOfLandscapeRows = rotated.rows;
    return layout;
}

static UIView *findPageControl(UIView *view) {
    if ([view isKindOfClass:pageControlClass]) return view;
    for (UIView *child in view.subviews) {
        UIView *indicator = findPageControl(child);
        if (indicator) return indicator;
    }
    return nil;
}

static BOOL homeContainer(UIView *list, IPadHomeInsets *insets) {
    UIView *root = list.superview;
    while (root && ![root isKindOfClass:rootFolderClass]) root = root.superview;
    UIWindowScene *scene = root.window.windowScene;
    if (!scene || !CGSizeEqualToSize(root.bounds.size, list.bounds.size)) return NO;

    UIView *indicator = objc_getAssociatedObject(root, &pageControlKey);
    if (!indicator || ![indicator isDescendantOfView:root]) {
        indicator = findPageControl(root);
        if (!indicator) return NO;
        objc_setAssociatedObject(root, &pageControlKey, indicator, OBJC_ASSOCIATION_RETAIN_NONATOMIC);
    }
    if (CGRectIsEmpty(indicator.bounds)) return NO;

    CGRect status = scene.statusBarManager.statusBarFrame;
    UIEdgeInsets safe = root.safeAreaInsets;
    double top = safe.top;
    if (!CGRectIsEmpty(status)) {
        CGRect bar = [root convertRect:status fromCoordinateSpace:scene.effectiveGeometry.coordinateSpace];
        double barTop = CGRectGetMinY(bar) - CGRectGetMinY(root.bounds);
        if (bar.size.width >= root.bounds.size.width / 2 && barTop >= -1 && barTop <= safe.top + 1) {
            top = fmax(top, barTop + bar.size.height);
        } else {
            // During rotation the virtual screen can still report the status bar on a
            // side of the scene. Its thickness and the root's top safe area stay valid.
            top = fmax(top, fmin(status.size.width, status.size.height));
        }
    }
    CGRect footer = [indicator convertRect:indicator.bounds toView:root];
    // Use the folder's coordinates. Individual lists move as pages scroll.
    double bottom = CGRectGetMaxY(root.bounds) - CGRectGetMinY(footer);
    if (!(top >= 0 && bottom >= 0 && top + bottom < root.bounds.size.height)) return NO;
    *insets = (IPadHomeInsets){top, safe.left, bottom, safe.right};
    return YES;
}

static unsigned widgetFootprints(id<IPadHomeList> list, CGSize appIcon,
                                 IPadHomeWidget *widgets, unsigned capacity) {
    id<IPadHomeIconModel> model = [list model];
    if (![(id)model respondsToSelector:@selector(icons)]) return 0;
    id<NSFastEnumeration> icons = [model icons];
    if (![(id)icons respondsToSelector:@selector(countByEnumeratingWithState:objects:count:)]) return 0;

    unsigned count = 0;
    for (id<IPadHomeIcon> icon in icons) {
        if (![(id)icon respondsToSelector:@selector(gridSizeClass)]) continue;
        id family = [icon gridSizeClass];
        if (!family) continue;
        IPadNativeGridSize span = [list iconGridSizeForClass:family];
        if (!span.columns || !span.rows) continue;
        CGSize size = [list iconImageSizeForGridSizeClass:family];
        // A small widget has one cell like an app icon, but its image occupies more of it.
        if (span.columns == 1 && span.rows == 1 &&
            size.width <= appIcon.width + 0.5 && size.height <= appIcon.height + 0.5) continue;
        if (!(size.width > 0 && size.height > 0) || count == capacity) return 0;
        widgets[count++] = (IPadHomeWidget){{span.columns, span.rows}, {size.width, size.height}};
    }
    return count;
}

static UIEdgeInsets homeInsets(UIView *view, SEL selector, NSInteger orientation) {
    UIEdgeInsets insets = nativeInsets(view, selector, orientation);
    if (fittingInsets || [deviceClass currentDevice].userInterfaceIdiom != UIUserInterfaceIdiomPad) return insets;
    id<IPadHomeList> list = (id)view;
    NSString *location = [list iconLocation];
    BOOL widgetPage = widgetLocation(location);
    if ((!widgetPage && ![location isEqualToString:@"SBIconLocationRoot"]) ||
        orientation != [list layoutOrientation]) return insets;

    IPadHomeSize page = {view.bounds.size.width, view.bounds.size.height};
    IPadHomeInsets container;
    if (!iPadHomeUsesAdaptiveLayout(page) || !homeContainer(view, &container)) return insets;
    BOOL wide = page.width > page.height ||
                (page.width == page.height && UIInterfaceOrientationIsPortrait(orientation));
    IPadHomeGrid grid = iPadHomeGrid(wide, widgetPage);
    // These SpringBoard getters can consult layout metrics themselves.
    fittingInsets = true;
    CGSize icon = [list alignmentIconSize];
    IPadHomeWidget widgets[32];
    unsigned count = widgetPage ? widgetFootprints(list, icon, widgets, sizeof widgets / sizeof *widgets) : 0;
    fittingInsets = false;

    IPadHomeInsets adjusted;
    if ((widgetPage && !count) ||
        !iPadHomeFitInsets(page, container, grid, (IPadHomeSize){icon.width, icon.height},
                           icon.height * 0.25, widgets, count, &adjusted)) return insets;
    return UIEdgeInsetsMake(adjusted.top, adjusted.left, adjusted.bottom, adjusted.right);
}

static void installGridSelection(void) {
    Class provider = objc_lookUpClass("SBHDefaultIconListLayoutProvider");
    configurationClass = objc_lookUpClass("SBIconListGridLayoutConfiguration");
    SEL selector = sel_registerName("layoutForIconLocation:");
    Method method = class_getInstanceMethod(provider, selector);
    if (!method || strcmp(method_getTypeEncoding(method), "@24@0:8@16")) return;

    const char *getters[] = {"numberOfPortraitColumns", "numberOfPortraitRows",
                             "numberOfLandscapeColumns", "numberOfLandscapeRows"};
    const char *setters[] = {"setNumberOfPortraitColumns:", "setNumberOfPortraitRows:",
                             "setNumberOfLandscapeColumns:", "setNumberOfLandscapeRows:"};
    for (size_t i = 0; i < sizeof getters / sizeof *getters; ++i) {
        Method getter = class_getInstanceMethod(configurationClass, sel_registerName(getters[i]));
        Method setter = class_getInstanceMethod(configurationClass, sel_registerName(setters[i]));
        if (!getter || !setter || strcmp(method_getTypeEncoding(getter), "Q16@0:8") ||
            strcmp(method_getTypeEncoding(setter), "v24@0:8Q16")) return;
    }

    nativeLayout = (void *)method_getImplementation(method);
    if (!class_addMethod(provider, selector, (IMP)homeLayout, method_getTypeEncoding(method)))
        method_setImplementation(method, (IMP)homeLayout);
}

__attribute__((constructor)) static void adjustIPadHomeGrid(void) {
    if (strcmp(getprogname(), "SpringBoard")) return;

    // SpringBoardHome's private selectors and edge-inset ABI were checked against
    // iPadOS 27.2.1. Leave other versions alone if the interface differs.
    Class listClass = objc_lookUpClass("SBIconListView");
    screenClass = objc_lookUpClass("UIScreen");
    deviceClass = objc_lookUpClass("UIDevice");
    if (!screenClass || !deviceClass) return;
    installGridSelection();
    rootFolderClass = objc_lookUpClass("SBRootFolderView");
    pageControlClass = objc_lookUpClass("SBIconListPageControl");
    if (!rootFolderClass || !pageControlClass) return;
    SEL selector = sel_registerName("layoutInsetsForOrientation:");
    Method method = class_getInstanceMethod(listClass, selector);
    if (!method || method_getNumberOfArguments(method) != 3) return;
    const struct { SEL selector; const char *type; } getters[] = {
        {@selector(iconLocation), "@16@0:8"},
        {@selector(layoutOrientation), "q16@0:8"},
        {@selector(alignmentIconSize), "{CGSize=dd}16@0:8"},
        {@selector(model), "@16@0:8"},
        {@selector(iconGridSizeForClass:), "{SBHIconGridSize=SS}24@0:8@16"},
        {@selector(iconImageSizeForGridSizeClass:), "{CGSize=dd}24@0:8@16"},
    };
    for (size_t i = 0; i < sizeof getters / sizeof *getters; ++i) {
        Method getter = class_getInstanceMethod(listClass, getters[i].selector);
        if (!getter || strcmp(method_getTypeEncoding(getter), getters[i].type)) return;
    }
    char result[128], argument[16];
    method_getReturnType(method, result, sizeof result);
    method_getArgumentType(method, 2, argument, sizeof argument);
    if (strcmp(result, @encode(UIEdgeInsets)) || (strcmp(argument, "q") && strcmp(argument, "Q"))) return;

    nativeInsets = (void *)method_getImplementation(method);
    if (!class_addMethod(listClass, selector, (IMP)homeInsets, method_getTypeEncoding(method)))
        method_setImplementation(method, (IMP)homeInsets);
}
