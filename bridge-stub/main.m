// SPDX-License-Identifier: GPL-3.0-or-later
// Step 1 test piece: a stub iPadOS app standing in for one Android app.
// Info.plist must carry the key IDAndroidPackage (e.g. "com.roblox.client").
// Build with the iOS SDK for arm64e, like the other guest programs.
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
@property(strong, nonatomic) UIWindow *window;
@end

@implementation StubDelegate

- (BOOL)application:(UIApplication *)application
    didFinishLaunchingWithOptions:(NSDictionary *)options {
    self.window = [[UIWindow alloc] initWithFrame:UIScreen.mainScreen.bounds];
    UIViewController *vc = [UIViewController new];
    vc.view.backgroundColor = UIColor.blackColor;
    self.window.rootViewController = vc;
    [self.window makeKeyAndVisible];
    return YES;
}

// Runs on first launch and every time the icon is tapped again.
- (void)applicationDidBecomeActive:(UIApplication *)application {
    NSString *pkg = NSBundle.mainBundle.infoDictionary[@"IDAndroidPackage"];
    dispatch_async(dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^{
        BOOL ok = SendLaunch(pkg);
        NSLog(@"[idbridge] launch %@ -> %@", pkg, ok ? @"OK" : @"FAILED");
    });
}

@end

int main(int argc, char *argv[]) {
    @autoreleasepool {
        return UIApplicationMain(argc, argv, nil, NSStringFromClass([StubDelegate class]));
    }
}
