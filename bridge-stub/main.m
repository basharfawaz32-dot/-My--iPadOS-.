// SPDX-License-Identifier: GPL-3.0-or-later
// A stub iPadOS app standing in for one Android app. StoreBackend writes its Info.plist (the
// key IDAndroidPackage, e.g. "com.roblox.client"; the scene class StubScene) and icon.
// Built by scripts/build-appstore.sh with the iOS SDK.
#import <UIKit/UIKit.h>
#include <arpa/inet.h>
#include <netinet/in.h>
#include <sys/socket.h>
#include <unistd.h>

#define BRIDGE_PORT 27050

// Sends "<package>\n" to the Android app's bridge and returns YES on "OK".
static BOOL SendLaunch(NSString *pkg) {
    if (pkg.length == 0) return NO;
    int fd = socket(AF_INET, SOCK_STREAM, 0);
    if (fd < 0) return NO;

    struct timeval tv = {3, 0};
    setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof tv);
    setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof tv);

    struct sockaddr_in addr = {0};
    addr.sin_family = AF_INET;
    addr.sin_port = htons(BRIDGE_PORT);
    inet_pton(AF_INET, "127.0.0.1", &addr.sin_addr);

    BOOL ok = NO;
    if (connect(fd, (struct sockaddr *)&addr, sizeof addr) == 0) {
        NSString *msg = [pkg stringByAppendingString:@"\n"];
        const char *c = msg.UTF8String;
        if (write(fd, c, strlen(c)) > 0) {
            char buf[8] = {0};
            ssize_t n = read(fd, buf, sizeof buf - 1);
            ok = (n >= 2 && buf[0] == 'O' && buf[1] == 'K');
        }
    }
    close(fd);
    return ok;
}

@interface StubDelegate : UIResponder <UIApplicationDelegate>
@end
@implementation StubDelegate
@end

static NSString *L(NSString *en, NSString *ar) {
    return [NSLocale.preferredLanguages.firstObject hasPrefix:@"ar"] ? ar : en;
}

// The scene the stub's Info.plist names (StubScene): the app's icon and name come up as an app
// opens, the Android app is asked for, and the stub steps back to the Home Screen so that coming
// back from the Android app finds iPadOS there and not a black screen.
@interface StubScene : UIResponder <UIWindowSceneDelegate>
@property(strong, nonatomic) UIWindow *window;
@property(strong, nonatomic) UIImageView *icon;
@property(strong, nonatomic) UILabel *label;
@property(strong, nonatomic) UIActivityIndicatorView *spinner;
@property(nonatomic) BOOL busy;
@end

@implementation StubScene

- (void)scene:(UIScene *)scene willConnectToSession:(UISceneSession *)session options:(UISceneConnectionOptions *)options {
    self.window = [[UIWindow alloc] initWithWindowScene:(UIWindowScene *)scene];
    UIViewController *vc = [UIViewController new];
    vc.view.backgroundColor = [UIColor colorWithWhite:0.06 alpha:1];
    NSString *name = NSBundle.mainBundle.infoDictionary[@"CFBundleDisplayName"] ?: @"";
    NSString *file = [NSBundle.mainBundle pathForResource:@"AppIcon83.5x83.5@2x~ipad" ofType:@"png"]
        ?: [NSBundle.mainBundle pathForResource:@"AppIcon60x60@2x" ofType:@"png"];
    UIImage *img = file ? [UIImage imageWithContentsOfFile:file] : nil;
    self.icon = [[UIImageView alloc] initWithImage:img];
    self.icon.contentMode = UIViewContentModeScaleAspectFill;
    self.icon.clipsToBounds = YES;
    self.icon.layer.cornerCurve = kCACornerCurveContinuous;
    self.icon.layer.cornerRadius = 128 * 0.2237;
    self.icon.bounds = CGRectMake(0, 0, 128, 128);
    self.icon.autoresizingMask = UIViewAutoresizingFlexibleLeftMargin | UIViewAutoresizingFlexibleRightMargin
        | UIViewAutoresizingFlexibleTopMargin | UIViewAutoresizingFlexibleBottomMargin;
    self.label = [UILabel new];
    self.label.text = name;
    self.label.textColor = UIColor.whiteColor;
    self.label.font = [UIFont systemFontOfSize:20 weight:UIFontWeightSemibold];
    self.label.textAlignment = NSTextAlignmentCenter;
    self.spinner = [[UIActivityIndicatorView alloc] initWithActivityIndicatorStyle:UIActivityIndicatorViewStyleMedium];
    self.spinner.color = [UIColor colorWithWhite:1 alpha:0.7];
    for (UIView *v in @[self.icon, self.label, self.spinner]) [vc.view addSubview:v];
    self.window.rootViewController = vc;
    [self.window makeKeyAndVisible];
    [self place];
}

- (void)place {
    CGRect b = self.window.bounds;
    self.icon.center = CGPointMake(CGRectGetMidX(b), CGRectGetMidY(b) - 40);
    self.label.frame = CGRectMake(20, CGRectGetMidY(b) + 40, b.size.width - 40, 28);
    self.spinner.center = CGPointMake(CGRectGetMidX(b), CGRectGetMidY(b) + 96);
}

- (void)windowScene:(UIWindowScene *)ws didUpdateCoordinateSpace:(id<UICoordinateSpace>)old interfaceOrientation:(UIInterfaceOrientation)o traitCollection:(UITraitCollection *)t {
    [self place];
}

// Runs on first launch and every time the icon is tapped again.
- (void)sceneDidBecomeActive:(UIScene *)scene {
    if (self.busy) return;
    self.busy = YES;
    self.label.alpha = 0;
    self.icon.transform = CGAffineTransformMakeScale(0.6, 0.6);
    self.icon.alpha = 0;
    [self.spinner startAnimating];
    [UIView animateWithDuration:0.45 delay:0 usingSpringWithDamping:0.72 initialSpringVelocity:0.6 options:0 animations:^{
        self.icon.transform = CGAffineTransformIdentity;
        self.icon.alpha = 1;
        self.label.alpha = 1;
    } completion:nil];
    NSString *pkg = NSBundle.mainBundle.infoDictionary[@"IDAndroidPackage"];
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(0.55 * NSEC_PER_SEC)),
                   dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^{
        BOOL ok = SendLaunch(pkg);
        NSLog(@"[idbridge] launch %@ -> %@", pkg, ok ? @"OK" : @"FAILED");
        dispatch_async(dispatch_get_main_queue(), ^{
            if (!ok) self.label.text = L(@"Couldn't open the app", @"تعذر فتح التطبيق");
            [self.spinner stopAnimating];
            dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)((ok ? 0.8 : 2.0) * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
                [self stepBack];
            });
        });
    });
}

// Back to the Home Screen, as the app's own Home gesture does.
- (void)stepBack {
    UIApplication *app = UIApplication.sharedApplication;
    SEL suspend = NSSelectorFromString(@"suspend");
#pragma clang diagnostic push
#pragma clang diagnostic ignored "-Warc-performSelector-leaks"
    if ([app respondsToSelector:suspend]) [app performSelector:suspend];
#pragma clang diagnostic pop
    else exit(0);
    // On the next tap the scene is active again; the animation and the launch run once more.
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(1.0 * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
        self.busy = NO;
        self.label.text = NSBundle.mainBundle.infoDictionary[@"CFBundleDisplayName"] ?: @"";
    });
}

- (void)sceneDidDisconnect:(UIScene *)scene { self.window = nil; }

@end

int main(int argc, char *argv[]) {
    @autoreleasepool {
        return UIApplicationMain(argc, argv, nil, NSStringFromClass([StubDelegate class]));
    }
}
