// SPDX-License-Identifier: GPL-3.0-or-later
// The App Store of this project, a UIKit app that runs inside iPadOS (scripts/build-appstore.sh).
// It lists apps from the Android app's bridge (127.0.0.1:27050, BridgeServer / StoreBackend):
// Apple's public iTunes Search API merged with store/catalog.json. GET asks the bridge to
// install; the circle follows /status. It talks to nothing of Apple's but through the bridge.
#import <UIKit/UIKit.h>
#import <objc/runtime.h>

#define BRIDGE @"http://127.0.0.1:27050"

@interface LSApplicationWorkspace : NSObject
+ (instancetype)defaultWorkspace;
- (BOOL)openApplicationWithBundleID:(NSString *)identifier;
@end

static NSString *L(NSString *en, NSString *ar) {
  return [NSLocale.preferredLanguages.firstObject hasPrefix:@"ar"] ? ar : en;
}
static CGRect Flip(CGRect r, CGFloat width, UIView *v) {
  if (v.effectiveUserInterfaceLayoutDirection == UIUserInterfaceLayoutDirectionRightToLeft)
    r.origin.x = width - r.origin.x - r.size.width;
  return r;
}
static UIWindow *gWindow;

#pragma mark - Network

@interface Net : NSObject
+ (void)get:(NSString *)path query:(NSDictionary *)query done:(void (^)(NSDictionary *json, NSString *error))done;
@end
@implementation Net
+ (void)get:(NSString *)path query:(NSDictionary *)query done:(void (^)(NSDictionary *, NSString *))done {
  NSURLComponents *c = [NSURLComponents componentsWithString:BRIDGE];
  c.path = path;
  NSMutableArray *items = [NSMutableArray array];
  for (NSString *k in query) [items addObject:[NSURLQueryItem queryItemWithName:k value:[query[k] description]]];
  if (items.count) c.queryItems = items;
  NSMutableURLRequest *req = [NSMutableURLRequest requestWithURL:c.URL];
  req.timeoutInterval = 30;
  [[NSURLSession.sharedSession dataTaskWithRequest:req completionHandler:^(NSData *data, NSURLResponse *r, NSError *e) {
    NSDictionary *json = data ? [NSJSONSerialization JSONObjectWithData:data options:0 error:nil] : nil;
    NSString *err = nil;
    if (![json isKindOfClass:NSDictionary.class]) { json = nil; err = e.localizedDescription ?: @"no answer"; }
    else if ([json[@"ok"] isEqual:@NO]) err = json[@"error"] ?: @"error";
    dispatch_async(dispatch_get_main_queue(), ^{ done(err ? nil : json, err); });
  }] resume];
}
@end

#pragma mark - Images

static NSCache *Images(void) {
  static NSCache *cache; static dispatch_once_t once;
  dispatch_once(&once, ^{ cache = [NSCache new]; cache.countLimit = 200; });
  return cache;
}
static const void *kURLKey = &kURLKey;
@interface UIImageView (Remote)
- (void)loadURL:(NSString *)url;
@end
@implementation UIImageView (Remote)
- (void)loadURL:(NSString *)url {
  self.image = nil;
  objc_setAssociatedObject(self, kURLKey, url, OBJC_ASSOCIATION_COPY_NONATOMIC);
  if (!url.length) return;
  UIImage *hit = [Images() objectForKey:url];
  if (hit) { self.image = hit; return; }
  NSURL *u = [NSURL URLWithString:url];
  if (!u) return;
  __weak UIImageView *weak = self;
  [[NSURLSession.sharedSession dataTaskWithURL:u completionHandler:^(NSData *data, NSURLResponse *r, NSError *e) {
    UIImage *img = data ? [UIImage imageWithData:data] : nil;
    if (!img) return;
    [Images() setObject:img forKey:url];
    dispatch_async(dispatch_get_main_queue(), ^{
      UIImageView *me = weak;
      if (me && [objc_getAssociatedObject(me, kURLKey) isEqual:url]) me.image = img;
    });
  }] resume];
}
@end

#pragma mark - Store state

static NSString *const StoreChanged = @"StoreChanged";

@interface Store : NSObject
@property(nonatomic, strong) NSDictionary *sections;
@property(nonatomic, copy) NSString *error;
@property(nonatomic) BOOL loading;
+ (instancetype)shared;
- (void)reload;
- (NSArray *)apps:(NSString *)key;
- (NSDictionary *)stateOf:(NSDictionary *)app;
- (void)get:(NSDictionary *)app;
- (void)open:(NSDictionary *)app;
@end

@implementation Store {
  NSMutableDictionary *_over;   // bundle -> {state, progress}: what the bridge reported since the list was read
  NSTimer *_poll;
}
+ (instancetype)shared { static Store *s; static dispatch_once_t o; dispatch_once(&o, ^{ s = [Store new]; }); return s; }
- (instancetype)init { if ((self = [super init])) _over = [NSMutableDictionary dictionary]; return self; }
- (void)changed { [NSNotificationCenter.defaultCenter postNotificationName:StoreChanged object:nil]; }

- (void)reload {
  self.loading = YES; self.error = nil; [self changed];
  [Net get:@"/featured" query:nil done:^(NSDictionary *json, NSString *err) {
    self.loading = NO;
    if (json) self.sections = json[@"sections"]; else self.error = err;
    [self changed];
  }];
}
- (NSArray *)apps:(NSString *)key { return self.sections[key] ?: @[]; }
- (NSDictionary *)stateOf:(NSDictionary *)app {
  NSDictionary *o = _over[app[@"bundle"]];
  return o ?: @{@"state": app[@"state"] ?: @"get", @"progress": app[@"progress"] ?: @0};
}

- (void)alert:(NSString *)title message:(NSString *)message {
  UIAlertController *a = [UIAlertController alertControllerWithTitle:title message:message preferredStyle:UIAlertControllerStyleAlert];
  [a addAction:[UIAlertAction actionWithTitle:@"OK" style:UIAlertActionStyleDefault handler:nil]];
  UIViewController *top = gWindow.rootViewController;
  while (top.presentedViewController) top = top.presentedViewController;
  [top presentViewController:a animated:YES completion:nil];
}

- (void)get:(NSDictionary *)app {
  NSString *bundle = app[@"bundle"];
  if (!bundle.length || [[self stateOf:app][@"state"] isEqual:@"busy"]) return;
  _over[bundle] = @{@"state": @"busy", @"progress": @0};
  [self changed];
  [Net get:@"/install" query:@{@"bundle": bundle, @"name": app[@"name"] ?: @"", @"icon": app[@"icon"] ?: @""}
      done:^(NSDictionary *json, NSString *err) {
    if (err) { [self->_over removeObjectForKey:bundle]; [self changed]; [self alert:app[@"name"] message:err]; return; }
    [self startPolling];
  }];
}

- (void)startPolling {
  if (_poll) return;
  _poll = [NSTimer scheduledTimerWithTimeInterval:0.8 repeats:YES block:^(NSTimer *t) { [self tick]; }];
}
- (void)tick {
  BOOL any = NO;
  for (NSString *bundle in [_over.allKeys copy]) {
    if (![_over[bundle][@"state"] isEqual:@"busy"]) continue;
    any = YES;
    [Net get:@"/status" query:@{@"bundle": bundle} done:^(NSDictionary *json, NSString *err) {
      if (err) return;   // the next tick asks again
      NSString *state = json[@"state"];
      if ([state isEqual:@"busy"]) self->_over[bundle] = @{@"state": @"busy", @"progress": json[@"progress"] ?: @0};
      else if ([state isEqual:@"done"]) self->_over[bundle] = @{@"state": @"installed", @"progress": @1};
      else {
        [self->_over removeObjectForKey:bundle];
        if ([state isEqual:@"external"])
          [self alert:L(@"Google Play", @"Google Play") message:L(@"Finish getting the app in Google Play.", @"أكمل تحميل التطبيق من Google Play.")];
        else if ([state isEqual:@"error"]) [self alert:L(@"Could not get the app", @"تعذر تحميل التطبيق") message:json[@"message"] ?: @""];
      }
      [self changed];
    }];
  }
  if (!any) { [_poll invalidate]; _poll = nil; }
}

- (void)open:(NSDictionary *)app {
  NSString *ident = app[@"open"] ?: app[@"bundle"];
  LSApplicationWorkspace *w = [NSClassFromString(@"LSApplicationWorkspace") defaultWorkspace];
  if (![w openApplicationWithBundleID:ident])
    [self alert:app[@"name"] message:L(@"The app is not on the Home Screen yet.", @"التطبيق لم يظهر في الشاشة الرئيسية بعد.")];
}
@end

#pragma mark - Icons

@interface IconView : UIImageView
@end
@implementation IconView
- (instancetype)initWithFrame:(CGRect)f {
  if ((self = [super initWithFrame:f])) {
    self.clipsToBounds = YES;
    self.layer.cornerCurve = kCACornerCurveContinuous;
    self.layer.borderWidth = 0.5;
    self.layer.borderColor = [UIColor colorWithWhite:0.5 alpha:0.3].CGColor;
    self.backgroundColor = UIColor.tertiarySystemFillColor;
  }
  return self;
}
- (void)layoutSubviews {
  [super layoutSubviews];
  self.layer.cornerRadius = self.bounds.size.width * 0.2237;   // the Home Screen icon's curve
}
@end

#pragma mark - GET button

@interface GetButton : UIControl
@property(nonatomic) BOOL onDark;
- (void)setState:(NSString *)state progress:(float)progress;
@end
@implementation GetButton {
  UILabel *_label; CAShapeLayer *_track, *_ring, *_stop; NSString *_state;
}
- (instancetype)initWithFrame:(CGRect)f {
  if ((self = [super initWithFrame:f])) {
    _label = [UILabel new];
    _label.font = [UIFont systemFontOfSize:15 weight:UIFontWeightBold];
    _label.textAlignment = NSTextAlignmentCenter;
    [self addSubview:_label];
    _track = [CAShapeLayer layer]; _ring = [CAShapeLayer layer]; _stop = [CAShapeLayer layer];
    for (CAShapeLayer *l in @[_track, _ring]) { l.fillColor = nil; l.lineWidth = 2.5; [self.layer addSublayer:l]; }
    _ring.lineCap = kCALineCapRound;
    [self.layer addSublayer:_stop];
    [self applyColors];
  }
  return self;
}
- (void)setOnDark:(BOOL)onDark { _onDark = onDark; [self applyColors]; [self setState:_state ?: @"get" progress:_ring.strokeEnd]; }
- (UIColor *)tint { return _onDark ? UIColor.whiteColor : UIColor.systemBlueColor; }
- (void)applyColors {
  _label.textColor = [self tint];
  _track.strokeColor = [UIColor colorWithWhite:0.6 alpha:0.35].CGColor;
  _ring.strokeColor = [self tint].CGColor;
  _stop.fillColor = [self tint].CGColor;
}
- (void)layoutSubviews {
  [super layoutSubviews];
  _label.frame = self.bounds;
  CGFloat d = MIN(self.bounds.size.height, 28) - 2;
  CGPoint c = CGPointMake(CGRectGetMidX(self.bounds), CGRectGetMidY(self.bounds));
  UIBezierPath *circle = [UIBezierPath bezierPathWithArcCenter:c radius:d / 2 startAngle:-M_PI_2 endAngle:M_PI * 1.5 clockwise:YES];
  _track.path = circle.CGPath; _ring.path = circle.CGPath;
  _track.frame = _ring.frame = self.bounds;
  CGFloat q = d * 0.16;
  _stop.path = [UIBezierPath bezierPathWithRoundedRect:CGRectMake(c.x - q, c.y - q, q * 2, q * 2) cornerRadius:2].CGPath;
  [self setState:_state ?: @"get" progress:_ring.strokeEnd];
}
- (void)setState:(NSString *)state progress:(float)progress {
  _state = state;
  BOOL busy = [state isEqual:@"busy"];
  _label.hidden = busy;
  _track.hidden = _ring.hidden = _stop.hidden = !busy;
  self.backgroundColor = busy ? UIColor.clearColor
      : (_onDark ? [UIColor colorWithWhite:1 alpha:0.28] : UIColor.tertiarySystemFillColor);
  self.layer.cornerRadius = self.bounds.size.height / 2;
  _label.text = [state isEqual:@"installed"] ? L(@"OPEN", @"فتح") : L(@"GET", @"احصل");
  _ring.strokeEnd = MAX(0.05f, MIN(1.f, progress));
  if (busy && progress < 0.02) {
    if (![_ring animationForKey:@"spin"]) {
      CABasicAnimation *a = [CABasicAnimation animationWithKeyPath:@"transform.rotation.z"];
      a.toValue = @(M_PI * 2); a.duration = 1; a.repeatCount = HUGE_VALF;
      [_ring addAnimation:a forKey:@"spin"];
    }
  } else [_ring removeAnimationForKey:@"spin"];
}
@end

#pragma mark - Cells

static NSString *Stars(NSDictionary *app) {
  double r = [app[@"rating"] doubleValue]; long n = [app[@"ratings"] longValue];
  if (r <= 0) return @"";
  int full = (int)round(r);
  NSMutableString *s = [NSMutableString string];
  for (int i = 0; i < 5; i++) [s appendString:i < full ? @"★" : @"☆"];
  if (n >= 1000000) [s appendFormat:@" %.1fM", n / 1e6]; else if (n >= 1000) [s appendFormat:@" %.1fK", n / 1e3];
  else if (n > 0) [s appendFormat:@" %ld", n];
  return s;
}
static NSString *DateLine(void) {
  NSDateFormatter *f = [NSDateFormatter new];
  f.locale = NSLocale.currentLocale;
  [f setLocalizedDateFormatFromTemplate:@"EEEEMMMMd"];
  return [[f stringFromDate:NSDate.date] uppercaseStringWithLocale:NSLocale.currentLocale];
}
static UILabel *Label(CGFloat size, UIFontWeight weight, UIColor *color) {
  UILabel *l = [UILabel new];
  l.font = [UIFont systemFontOfSize:size weight:weight];
  l.textColor = color;
  return l;
}

@interface BaseCell : UICollectionViewCell
@property(nonatomic, strong) NSDictionary *app;
@property(nonatomic, strong) GetButton *get;
@property(nonatomic, copy) NSString *kicker;
@property(nonatomic) BOOL last;
- (void)configure:(NSDictionary *)app;
- (void)refreshState;
@end
@implementation BaseCell
- (instancetype)initWithFrame:(CGRect)f {
  if ((self = [super initWithFrame:f])) {
    _get = [[GetButton alloc] initWithFrame:CGRectMake(0, 0, 72, 28)];
    [_get addTarget:self action:@selector(tapped) forControlEvents:UIControlEventTouchUpInside];
  }
  return self;
}
- (void)tapped {
  NSDictionary *s = [Store.shared stateOf:self.app];
  if ([s[@"state"] isEqual:@"installed"]) [Store.shared open:self.app];
  else [Store.shared get:self.app];
}
- (void)refreshState {
  NSDictionary *s = [Store.shared stateOf:self.app];
  [self.get setState:s[@"state"] progress:[s[@"progress"] floatValue]];
}
- (void)configure:(NSDictionary *)app { self.app = app; [self refreshState]; }
@end

// A card of the Today tab and of the banners: the art, the headline, and the strip with the app.
@interface CardCell : BaseCell
@end
@implementation CardCell {
  UIImageView *_art; UIVisualEffectView *_veil, *_bar; CAGradientLayer *_top;
  UILabel *_kick, *_title, *_name, *_sub; IconView *_icon;
}
- (instancetype)initWithFrame:(CGRect)f {
  if ((self = [super initWithFrame:f])) {
    self.layer.shadowColor = UIColor.blackColor.CGColor;
    self.layer.shadowOpacity = 0.18; self.layer.shadowRadius = 14; self.layer.shadowOffset = CGSizeMake(0, 6);
    self.contentView.layer.cornerRadius = 22; self.contentView.layer.cornerCurve = kCACornerCurveContinuous;
    self.contentView.clipsToBounds = YES;
    self.contentView.backgroundColor = UIColor.systemGray5Color;
    _art = [UIImageView new]; _art.contentMode = UIViewContentModeScaleAspectFill; _art.clipsToBounds = YES;
    _veil = [[UIVisualEffectView alloc] initWithEffect:[UIBlurEffect effectWithStyle:UIBlurEffectStyleSystemMaterialDark]];
    _top = [CAGradientLayer layer];
    _top.colors = @[(id)[UIColor colorWithWhite:0 alpha:0.5].CGColor, (id)[UIColor colorWithWhite:0 alpha:0].CGColor];
    _kick = Label(13, UIFontWeightSemibold, [UIColor colorWithWhite:1 alpha:0.78]);
    _title = Label(32, UIFontWeightBold, UIColor.whiteColor);
    _title.adjustsFontSizeToFitWidth = YES; _title.minimumScaleFactor = 0.6;
    _bar = [[UIVisualEffectView alloc] initWithEffect:[UIBlurEffect effectWithStyle:UIBlurEffectStyleSystemThinMaterialDark]];
    _icon = [IconView new];
    _name = Label(15, UIFontWeightSemibold, UIColor.whiteColor);
    _sub = Label(13, UIFontWeightRegular, [UIColor colorWithWhite:1 alpha:0.7]);
    self.get.onDark = YES;
    [self.contentView addSubview:_art]; [self.contentView addSubview:_veil];
    [self.contentView.layer addSublayer:_top];
    [self.contentView addSubview:_kick]; [self.contentView addSubview:_title]; [self.contentView addSubview:_bar];
    for (UIView *v in @[_icon, _name, _sub, self.get]) [_bar.contentView addSubview:v];
  }
  return self;
}
- (void)configure:(NSDictionary *)app {
  [super configure:app];
  NSArray *shots = app[@"screenshots"];
  BOOL has = shots.count > 0;
  [_art loadURL:has ? shots[0] : app[@"icon"]];
  _veil.hidden = has;
  [_icon loadURL:app[@"icon"]];
  _kick.text = self.kicker; _title.text = app[@"name"]; _name.text = app[@"name"]; _sub.text = app[@"subtitle"];
}
- (void)layoutSubviews {
  [super layoutSubviews];
  CGFloat w = self.contentView.bounds.size.width, h = self.contentView.bounds.size.height, bh = 72;
  self.layer.shadowPath = [UIBezierPath bezierPathWithRoundedRect:self.bounds cornerRadius:22].CGPath;
  _art.frame = _veil.frame = self.contentView.bounds;
  _top.frame = CGRectMake(0, 0, w, h * 0.5);
  _kick.frame = Flip(CGRectMake(22, 20, w - 44, 16), w, self);
  _title.frame = Flip(CGRectMake(22, 38, w - 44, 40), w, self);
  _bar.frame = CGRectMake(0, h - bh, w, bh);
  _icon.frame = Flip(CGRectMake(14, 12, 48, 48), w, self);
  CGFloat tx = 74, tw = w - tx - 14 - 72 - 12;
  _name.frame = Flip(CGRectMake(tx, 16, tw, 20), w, self);
  _sub.frame = Flip(CGRectMake(tx, 37, tw, 18), w, self);
  self.get.frame = Flip(CGRectMake(w - 14 - 72, 22, 72, 28), w, self);
}
@end

// A row of the lists: the icon, the name and what it is, GET at the end, a hairline under it.
@interface RowCell : BaseCell
@end
@implementation RowCell {
  IconView *_icon; UILabel *_title, *_sub; UIView *_line;
}
- (instancetype)initWithFrame:(CGRect)f {
  if ((self = [super initWithFrame:f])) {
    _icon = [IconView new];
    _title = Label(17, UIFontWeightRegular, UIColor.labelColor);
    _sub = Label(14, UIFontWeightRegular, UIColor.secondaryLabelColor);
    _line = [UIView new]; _line.backgroundColor = UIColor.separatorColor;
    for (UIView *v in @[_icon, _title, _sub, self.get, _line]) [self.contentView addSubview:v];
  }
  return self;
}
- (void)configure:(NSDictionary *)app {
  [super configure:app];
  [_icon loadURL:app[@"icon"]];
  _title.text = app[@"name"]; _sub.text = app[@"subtitle"];
  _line.hidden = self.last;
}
- (void)layoutSubviews {
  [super layoutSubviews];
  CGFloat w = self.contentView.bounds.size.width, h = self.contentView.bounds.size.height;
  _icon.frame = Flip(CGRectMake(0, (h - 64) / 2, 64, 64), w, self);
  CGFloat tx = 80, tw = w - tx - 72 - 12;
  _title.frame = Flip(CGRectMake(tx, h / 2 - 22, tw, 22), w, self);
  _sub.frame = Flip(CGRectMake(tx, h / 2 + 2, tw, 18), w, self);
  self.get.frame = Flip(CGRectMake(w - 72, (h - 28) / 2, 72, 28), w, self);
  _line.frame = Flip(CGRectMake(tx, h - 0.5, w - tx, 0.5), w, self);
}
@end

// A search result: a row, and the first screenshots under it.
@interface ResultCell : BaseCell
@end
@implementation ResultCell {
  IconView *_icon; UILabel *_title, *_sub, *_stars; NSMutableArray<UIImageView *> *_shots;
}
- (instancetype)initWithFrame:(CGRect)f {
  if ((self = [super initWithFrame:f])) {
    _icon = [IconView new];
    _title = Label(17, UIFontWeightRegular, UIColor.labelColor);
    _sub = Label(14, UIFontWeightRegular, UIColor.secondaryLabelColor);
    _stars = Label(12, UIFontWeightRegular, UIColor.secondaryLabelColor);
    _shots = [NSMutableArray array];
    for (UIView *v in @[_icon, _title, _sub, _stars, self.get]) [self.contentView addSubview:v];
  }
  return self;
}
- (void)configure:(NSDictionary *)app {
  [super configure:app];
  [_icon loadURL:app[@"icon"]];
  _title.text = app[@"name"]; _sub.text = app[@"subtitle"]; _stars.text = Stars(app);
  for (UIView *v in _shots) [v removeFromSuperview];
  [_shots removeAllObjects];
  NSArray *urls = app[@"screenshots"];
  for (NSUInteger i = 0; i < MIN(urls.count, 3); i++) {
    UIImageView *v = [UIImageView new]; v.contentMode = UIViewContentModeScaleAspectFill; v.clipsToBounds = YES;
    v.layer.cornerRadius = 12; v.layer.cornerCurve = kCACornerCurveContinuous;
    v.layer.borderWidth = 0.5; v.layer.borderColor = [UIColor colorWithWhite:0.5 alpha:0.3].CGColor;
    v.backgroundColor = UIColor.tertiarySystemFillColor;
    [v loadURL:urls[i]]; [self.contentView addSubview:v]; [_shots addObject:v];
  }
  [self setNeedsLayout];
}
- (void)layoutSubviews {
  [super layoutSubviews];
  CGFloat w = self.contentView.bounds.size.width, h = self.contentView.bounds.size.height;
  _icon.frame = Flip(CGRectMake(0, 0, 72, 72), w, self);
  CGFloat tx = 88, tw = w - tx - 72 - 12;
  _title.frame = Flip(CGRectMake(tx, 8, tw, 22), w, self);
  _sub.frame = Flip(CGRectMake(tx, 31, tw, 18), w, self);
  _stars.frame = Flip(CGRectMake(tx, 51, tw, 16), w, self);
  self.get.frame = Flip(CGRectMake(w - 72, 22, 72, 28), w, self);
  CGFloat sw = floor((w - 20) / 3), sh = MAX(0, h - 88 - 16);
  for (NSUInteger i = 0; i < _shots.count; i++) _shots[i].frame = Flip(CGRectMake(i * (sw + 10), 88, sw, sh), w, self);
}
@end

@interface HeaderView : UICollectionReusableView
@property(nonatomic, strong) UILabel *label;
- (void)setTitle:(NSString *)title small:(BOOL)small;
@end
@implementation HeaderView
- (instancetype)initWithFrame:(CGRect)f {
  if ((self = [super initWithFrame:f])) { _label = [UILabel new]; [self addSubview:_label]; }
  return self;
}
- (void)setTitle:(NSString *)title small:(BOOL)small {
  _label.text = title;
  _label.font = small ? [UIFont systemFontOfSize:13 weight:UIFontWeightSemibold] : [UIFont systemFontOfSize:22 weight:UIFontWeightBold];
  _label.textColor = small ? UIColor.secondaryLabelColor : UIColor.labelColor;
}
- (void)layoutSubviews {
  [super layoutSubviews];
  CGFloat w = self.bounds.size.width;
  _label.frame = Flip(CGRectMake(20, 6, w - 40, self.bounds.size.height - 10), w, self);
}
@end

#pragma mark - App page

@interface DetailVC : UIViewController
@property(nonatomic, strong) NSDictionary *app;
@end
@implementation DetailVC {
  UIScrollView *_scroll, *_shots; IconView *_icon; GetButton *_get;
  UILabel *_title, *_sub, *_meta, *_previewHdr, *_desc; NSMutableArray<UIImageView *> *_shotViews;
}
- (void)viewDidLoad {
  [super viewDidLoad];
  self.view.backgroundColor = UIColor.systemBackgroundColor;
  self.navigationItem.largeTitleDisplayMode = UINavigationItemLargeTitleDisplayModeNever;
  _scroll = [[UIScrollView alloc] initWithFrame:self.view.bounds];
  _scroll.autoresizingMask = UIViewAutoresizingFlexibleWidth | UIViewAutoresizingFlexibleHeight;
  _scroll.alwaysBounceVertical = YES;
  [self.view addSubview:_scroll];
  _icon = [IconView new]; [_icon loadURL:self.app[@"icon"]];
  _title = Label(26, UIFontWeightBold, UIColor.labelColor); _title.numberOfLines = 2; _title.text = self.app[@"name"];
  _sub = Label(15, UIFontWeightRegular, UIColor.secondaryLabelColor); _sub.text = self.app[@"subtitle"];
  _meta = Label(14, UIFontWeightRegular, UIColor.secondaryLabelColor);
  NSString *stars = Stars(self.app);
  double r = [self.app[@"rating"] doubleValue];
  _meta.text = r > 0 ? [NSString stringWithFormat:@"%.1f  %@", r, stars] : @"";
  _get = [[GetButton alloc] initWithFrame:CGRectMake(0, 0, 76, 30)];
  [_get addTarget:self action:@selector(tapped) forControlEvents:UIControlEventTouchUpInside];
  _previewHdr = Label(22, UIFontWeightBold, UIColor.labelColor); _previewHdr.text = L(@"Preview", @"معاينة");
  _shots = [UIScrollView new]; _shots.showsHorizontalScrollIndicator = NO;
  _shots.semanticContentAttribute = UISemanticContentAttributeForceLeftToRight;
  _shotViews = [NSMutableArray array];
  NSArray *urls = self.app[@"screenshots"];
  for (NSUInteger i = 0; i < MIN(urls.count, 10); i++) {
    UIImageView *v = [UIImageView new]; v.contentMode = UIViewContentModeScaleAspectFill; v.clipsToBounds = YES;
    v.layer.cornerRadius = 14; v.layer.cornerCurve = kCACornerCurveContinuous;
    v.layer.borderWidth = 0.5; v.layer.borderColor = [UIColor colorWithWhite:0.5 alpha:0.3].CGColor;
    v.backgroundColor = UIColor.tertiarySystemFillColor;
    [v loadURL:urls[i]]; [_shots addSubview:v]; [_shotViews addObject:v];
  }
  _desc = Label(15, UIFontWeightRegular, UIColor.labelColor); _desc.numberOfLines = 0; _desc.text = self.app[@"desc"];
  for (UIView *v in @[_icon, _title, _sub, _meta, _get, _previewHdr, _shots, _desc]) [_scroll addSubview:v];
  _previewHdr.hidden = _shots.hidden = _shotViews.count == 0;
  [NSNotificationCenter.defaultCenter addObserver:self selector:@selector(refresh) name:StoreChanged object:nil];
  [self refresh];
}
- (void)tapped {
  if ([[Store.shared stateOf:self.app][@"state"] isEqual:@"installed"]) [Store.shared open:self.app];
  else [Store.shared get:self.app];
}
- (void)refresh {
  NSDictionary *s = [Store.shared stateOf:self.app];
  [_get setState:s[@"state"] progress:[s[@"progress"] floatValue]];
}
- (void)viewDidLayoutSubviews {
  [super viewDidLayoutSubviews];
  CGFloat w = self.view.bounds.size.width, y = 16;
  _scroll.frame = self.view.bounds;
  _icon.frame = Flip(CGRectMake(20, y, 118, 118), w, self.view);
  CGFloat tx = 154, tw = w - tx - 20;
  _title.frame = Flip(CGRectMake(tx, y, tw, 60), w, self.view);
  [_title sizeToFit];
  _title.frame = Flip(CGRectMake(tx, y, tw, MIN(_title.frame.size.height, 64)), w, self.view);
  _sub.frame = Flip(CGRectMake(tx, y + 66, tw, 20), w, self.view);
  _get.frame = Flip(CGRectMake(tx, y + 118 - 30, 76, 30), w, self.view);
  y += 118 + 14;
  _meta.frame = Flip(CGRectMake(20, y, w - 40, 20), w, self.view);
  y += _meta.text.length ? 36 : 12;
  if (_shotViews.count) {
    _previewHdr.frame = Flip(CGRectMake(20, y, w - 40, 28), w, self.view);
    y += 38;
    CGFloat sh = MIN(w > 900 ? 460 : 400, MAX(240, w * 0.9)), sw = sh * 0.5, x = 20;
    _shots.frame = CGRectMake(0, y, w, sh);
    for (UIImageView *v in _shotViews) { v.frame = CGRectMake(x, 0, sw, sh); x += sw + 12; }
    _shots.contentSize = CGSizeMake(x + 8, sh);
    y += sh + 20;
  }
  CGSize fit = [_desc sizeThatFits:CGSizeMake(w - 40, CGFLOAT_MAX)];
  _desc.frame = Flip(CGRectMake(20, y, w - 40, fit.height), w, self.view);
  y += fit.height + 40;
  _scroll.contentSize = CGSizeMake(w, y);
}
@end

#pragma mark - Feed

@interface FeedVC : UIViewController <UICollectionViewDataSource, UICollectionViewDelegate, UISearchResultsUpdating>
@property(nonatomic, copy) NSString *key;      // today | games | apps | search
@end
@implementation FeedVC {
  UICollectionView *_grid; UILabel *_note; UIButton *_retry; NSArray *_found; NSTimer *_debounce;
  NSArray<NSDictionary *> *_sections; NSString *_sig; BOOL _typing;
}
- (void)viewDidLoad {
  [super viewDidLoad];
  self.view.backgroundColor = UIColor.systemBackgroundColor;
  __weak FeedVC *weak = self;
  UICollectionViewCompositionalLayout *layout = [[UICollectionViewCompositionalLayout alloc]
      initWithSectionProvider:^NSCollectionLayoutSection *(NSInteger s, id<NSCollectionLayoutEnvironment> env) {
    return [weak layoutSection:s width:env.container.effectiveContentSize.width];
  }];
  _grid = [[UICollectionView alloc] initWithFrame:self.view.bounds collectionViewLayout:layout];
  _grid.autoresizingMask = UIViewAutoresizingFlexibleWidth | UIViewAutoresizingFlexibleHeight;
  _grid.backgroundColor = UIColor.clearColor;
  _grid.dataSource = self; _grid.delegate = self; _grid.alwaysBounceVertical = YES;
  [_grid registerClass:CardCell.class forCellWithReuseIdentifier:@"card"];
  [_grid registerClass:RowCell.class forCellWithReuseIdentifier:@"row"];
  [_grid registerClass:ResultCell.class forCellWithReuseIdentifier:@"result"];
  [_grid registerClass:HeaderView.class forSupplementaryViewOfKind:UICollectionElementKindSectionHeader withReuseIdentifier:@"hdr"];
  UIRefreshControl *rc = [UIRefreshControl new];
  [rc addTarget:self action:@selector(pull:) forControlEvents:UIControlEventValueChanged];
  if (![self.key isEqual:@"search"]) _grid.refreshControl = rc;
  [self.view addSubview:_grid];
  _note = [UILabel new]; _note.numberOfLines = 0; _note.textAlignment = NSTextAlignmentCenter;
  _note.textColor = UIColor.secondaryLabelColor; _note.font = [UIFont systemFontOfSize:16];
  [self.view addSubview:_note];
  _retry = [UIButton buttonWithType:UIButtonTypeSystem];
  [_retry setTitle:L(@"Try again", @"حاول مرة أخرى") forState:UIControlStateNormal];
  [_retry addTarget:self action:@selector(pull:) forControlEvents:UIControlEventTouchUpInside];
  [self.view addSubview:_retry];
  [NSNotificationCenter.defaultCenter addObserver:self selector:@selector(storeChanged) name:StoreChanged object:nil];
  if ([self.key isEqual:@"search"]) {
    UISearchController *sc = [[UISearchController alloc] initWithSearchResultsController:nil];
    sc.searchResultsUpdater = self; sc.obscuresBackgroundDuringPresentation = NO;
    sc.searchBar.placeholder = L(@"Games, Apps and More", @"الألعاب والتطبيقات والمزيد");
    self.navigationItem.searchController = sc; self.navigationItem.hidesSearchBarWhenScrolling = NO;
    self.definesPresentationContext = YES;
  }
  [self storeChanged];
}
- (void)pull:(id)sender {
  [Store.shared reload];
  if ([sender isKindOfClass:UIRefreshControl.class]) [(UIRefreshControl *)sender endRefreshing];
}
- (NSArray *)items {
  return [self.key isEqual:@"search"] ? (_found ?: @[]) : [Store.shared apps:self.key];
}

// `items` as lists of nine, each under its own title.
static void AddLists(NSMutableArray *secs, NSArray *items, BOOL games, NSUInteger maxSections) {
  NSArray *titles = games
      ? @[L(@"Top Free Games", @"أفضل الألعاب المجانية"), L(@"Games We Love", @"ألعاب نحبها"), L(@"Popular Now", @"رائج الآن"),
          L(@"New and Noteworthy", @"جديد ومميّز"), L(@"More to Explore", @"المزيد للاستكشاف")]
      : @[L(@"Top Free Apps", @"أفضل التطبيقات المجانية"), L(@"Apps We Love", @"تطبيقات نحبها"), L(@"Popular Now", @"رائج الآن"),
          L(@"New and Noteworthy", @"جديد ومميّز"), L(@"More to Explore", @"المزيد للاستكشاف")];
  for (NSUInteger s = 0, i = 0; i < items.count && s < maxSections; s++, i += 9)
    [secs addObject:@{@"kind": @"list", @"title": titles[MIN(s, titles.count - 1)],
                      @"items": [items subarrayWithRange:NSMakeRange(i, MIN(9, items.count - i))]}];
}

// What is on the page: Today is cards and lists; Games and Apps have banners and lists; search, its
// results, or suggestions before anything is typed.
- (NSArray<NSDictionary *> *)buildSections {
  NSArray *items = [self items];
  NSMutableArray *secs = [NSMutableArray array];
  BOOL search = [self.key isEqual:@"search"];
  if ([self.key isEqual:@"today"]) {
    if (items.count) [secs addObject:@{@"kind": @"banner", @"today": @YES, @"title": DateLine(), @"small": @YES, @"items": items}];
    AddLists(secs, [Store.shared apps:@"apps"], NO, 4);
    AddLists(secs, [Store.shared apps:@"games"], YES, 4);
  } else if (search) {
    if (items.count) [secs addObject:@{@"kind": @"result", @"items": items}];
    else if (!_typing) {
      NSMutableArray *mix = [NSMutableArray array];
      NSArray *a = [Store.shared apps:@"apps"], *g = [Store.shared apps:@"games"];
      for (NSUInteger i = 0; i < MAX(a.count, g.count) && mix.count < 18; i++) {
        if (i < a.count) [mix addObject:a[i]];
        if (i < g.count) [mix addObject:g[i]];
      }
      for (NSUInteger i = 0; i < mix.count; i += 9)
        [secs addObject:@{@"kind": @"list", @"title": i == 0 ? L(@"Suggested for You", @"مقترح لك") : L(@"Popular Now", @"رائج الآن"),
                          @"items": [mix subarrayWithRange:NSMakeRange(i, MIN(9, mix.count - i))]}];
    }
  } else {
    BOOL games = [self.key isEqual:@"games"];
    NSUInteger i = 0;
    if (items.count > 6) {
      [secs addObject:@{@"kind": @"banner", @"items": [items subarrayWithRange:NSMakeRange(0, 3)], @"kick": L(@"FEATURED", @"مميّز")}];
      i = 3;
    }
    if (i < items.count) AddLists(secs, [items subarrayWithRange:NSMakeRange(i, items.count - i)], games, NSUIntegerMax);
  }
  return secs;
}

- (NSCollectionLayoutSection *)layoutSection:(NSInteger)s width:(CGFloat)width {
  NSDictionary *sec = s < (NSInteger)_sections.count ? _sections[s] : @{@"kind": @"list"};
  NSString *kind = sec[@"kind"];
  CGFloat w = MAX(width, 320), side = 20, gap = 16;
  NSCollectionLayoutItem *item = [NSCollectionLayoutItem itemWithLayoutSize:
      [NSCollectionLayoutSize sizeWithWidthDimension:[NSCollectionLayoutDimension fractionalWidthDimension:1]
                                     heightDimension:[NSCollectionLayoutDimension fractionalHeightDimension:1]]];
  NSCollectionLayoutSection *section;
  if ([kind isEqual:@"card"] || [kind isEqual:@"result"]) {
    int cols = w > 900 ? 2 : 1;
    CGFloat cw = floor((w - 2 * side - gap * (cols - 1)) / cols), ch;
    if ([kind isEqual:@"card"]) ch = MIN(cw * 1.1, 520);
    else ch = 88 + floor((cw - 20) / 3) * 1.9 + 16;
    NSCollectionLayoutGroup *g = [NSCollectionLayoutGroup horizontalGroupWithLayoutSize:
        [NSCollectionLayoutSize sizeWithWidthDimension:[NSCollectionLayoutDimension fractionalWidthDimension:1]
                                       heightDimension:[NSCollectionLayoutDimension absoluteDimension:ch]]
        repeatingSubitem:item count:cols];
    g.interItemSpacing = [NSCollectionLayoutSpacing fixedSpacing:gap];
    section = [NSCollectionLayoutSection sectionWithGroup:g];
    section.interGroupSpacing = gap;
    section.contentInsets = NSDirectionalEdgeInsetsMake(4, side, 24, side);
  } else if ([kind isEqual:@"banner"]) {
    CGFloat gw = w > 900 ? floor((w - 2 * side - gap) / 2) : w - 2 * side - 12, gh = [sec[@"today"] boolValue] ? MIN(gw * 1.08, 560) : MIN(gw * 0.8, 420);
    NSCollectionLayoutGroup *g = [NSCollectionLayoutGroup horizontalGroupWithLayoutSize:
        [NSCollectionLayoutSize sizeWithWidthDimension:[NSCollectionLayoutDimension absoluteDimension:gw]
                                       heightDimension:[NSCollectionLayoutDimension absoluteDimension:gh]]
        repeatingSubitem:item count:1];
    section = [NSCollectionLayoutSection sectionWithGroup:g];
    section.orthogonalScrollingBehavior = UICollectionLayoutSectionOrthogonalScrollingBehaviorGroupPaging;
    section.interGroupSpacing = gap;
    section.contentInsets = NSDirectionalEdgeInsetsMake(4, side, 24, side);
  } else {
    CGFloat gw = w > 1100 ? floor((w - 2 * side - 2 * gap) / 3) : (w > 700 ? floor((w - 2 * side - gap) / 2) : w - 2 * side - 12);
    NSCollectionLayoutItem *row = [NSCollectionLayoutItem itemWithLayoutSize:
        [NSCollectionLayoutSize sizeWithWidthDimension:[NSCollectionLayoutDimension fractionalWidthDimension:1]
                                       heightDimension:[NSCollectionLayoutDimension absoluteDimension:84]]];
    NSCollectionLayoutGroup *g = [NSCollectionLayoutGroup verticalGroupWithLayoutSize:
        [NSCollectionLayoutSize sizeWithWidthDimension:[NSCollectionLayoutDimension absoluteDimension:gw]
                                       heightDimension:[NSCollectionLayoutDimension absoluteDimension:84 * 3]]
        repeatingSubitem:row count:3];
    section = [NSCollectionLayoutSection sectionWithGroup:g];
    section.orthogonalScrollingBehavior = UICollectionLayoutSectionOrthogonalScrollingBehaviorGroupPaging;
    section.interGroupSpacing = gap;
    section.contentInsets = NSDirectionalEdgeInsetsMake(0, side, 20, side);
  }
  if ([sec[@"title"] length]) {
    BOOL small = [sec[@"small"] boolValue];
    NSCollectionLayoutBoundarySupplementaryItem *h = [NSCollectionLayoutBoundarySupplementaryItem
        boundarySupplementaryItemWithLayoutSize:[NSCollectionLayoutSize
            sizeWithWidthDimension:[NSCollectionLayoutDimension fractionalWidthDimension:1]
                   heightDimension:[NSCollectionLayoutDimension absoluteDimension:small ? 30 : 46]]
                                     elementKind:UICollectionElementKindSectionHeader alignment:NSRectAlignmentTop];
    section.boundarySupplementaryItems = @[h];
  }
  return section;
}

- (void)storeChanged {
  BOOL search = [self.key isEqual:@"search"];
  NSString *note = nil;
  if (!search && ![self items].count) {
    if (Store.shared.loading) note = L(@"Loading…", @"جارٍ التحميل…");
    else if (Store.shared.error) note = [L(@"Can't reach the Android side of iDroid.\n", @"تعذر الاتصال بجانب أندرويد.\n") stringByAppendingString:Store.shared.error];
    else note = L(@"Nothing here yet.", @"لا شيء هنا بعد.");
  }
  _note.text = note; _note.hidden = note == nil;
  _retry.hidden = !(note && Store.shared.error && !Store.shared.loading);
  [self.view setNeedsLayout];
  // The page is built again only when what it lists changed; a progress tick only repaints what is on screen.
  NSArray *secs = [self buildSections];
  NSMutableString *sig = [NSMutableString string];
  for (NSDictionary *d in secs) {
    [sig appendString:d[@"kind"]];
    for (NSDictionary *a in d[@"items"]) [sig appendFormat:@"|%@", a[@"bundle"]];
    [sig appendString:@";"];
  }
  if (![sig isEqual:_sig]) {
    _sig = sig; _sections = secs;
    [UIView performWithoutAnimation:^{
      [self->_grid reloadData];
      [self->_grid layoutIfNeeded];
    }];
  } else for (BaseCell *c in _grid.visibleCells) {
    NSIndexPath *ip = [_grid indexPathForCell:c];
    if (!ip) continue;
    NSDictionary *app = _sections[ip.section][@"items"][ip.item];
    if (![c.app[@"bundle"] isEqual:app[@"bundle"]]) [c configure:app]; else [c refreshState];
  }
}
- (void)viewDidLayoutSubviews {
  [super viewDidLayoutSubviews];
  _note.frame = CGRectMake(40, self.view.bounds.size.height / 2 - 70, self.view.bounds.size.width - 80, 90);
  _retry.frame = CGRectMake(self.view.bounds.size.width / 2 - 80, CGRectGetMaxY(_note.frame) + 4, 160, 40);
}
- (void)viewWillTransitionToSize:(CGSize)size withTransitionCoordinator:(id<UIViewControllerTransitionCoordinator>)c {
  [super viewWillTransitionToSize:size withTransitionCoordinator:c];
  [_grid.collectionViewLayout invalidateLayout];
}
- (void)updateSearchResultsForSearchController:(UISearchController *)sc {
  NSString *q = [sc.searchBar.text stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceCharacterSet];
  [_debounce invalidate];
  _typing = q.length > 0;
  if (!q.length) { _found = @[]; [self storeChanged]; return; }
  _debounce = [NSTimer scheduledTimerWithTimeInterval:0.45 repeats:NO block:^(NSTimer *t) {
    [Net get:@"/search" query:@{@"q": q} done:^(NSDictionary *json, NSString *err) {
      self->_found = json[@"apps"] ?: @[]; [self storeChanged];
    }];
  }];
}
- (void)collectionView:(UICollectionView *)v didSelectItemAtIndexPath:(NSIndexPath *)ip {
  DetailVC *d = [DetailVC new];
  d.app = _sections[ip.section][@"items"][ip.item];
  [self.navigationController pushViewController:d animated:YES];
}
- (NSInteger)numberOfSectionsInCollectionView:(UICollectionView *)v { return _sections.count; }
- (NSInteger)collectionView:(UICollectionView *)v numberOfItemsInSection:(NSInteger)s { return [_sections[s][@"items"] count]; }
- (UICollectionViewCell *)collectionView:(UICollectionView *)v cellForItemAtIndexPath:(NSIndexPath *)ip {
  NSDictionary *sec = _sections[ip.section];
  NSString *kind = sec[@"kind"];
  // banners are cards and lists are rows: only these three are registered
  NSString *reuse = [kind isEqual:@"banner"] ? @"card" : ([kind isEqual:@"list"] ? @"row" : kind);
  BaseCell *c = [v dequeueReusableCellWithReuseIdentifier:reuse forIndexPath:ip];
  if ([kind isEqual:@"card"])
    c.kicker = ip.item == 0 ? L(@"APP OF THE DAY", @"تطبيق اليوم") : L(@"GREAT TO GET", @"يستحق التجربة");
  else if ([kind isEqual:@"banner"])
    c.kicker = [sec[@"today"] boolValue] ? (ip.item == 0 ? L(@"APP OF THE DAY", @"تطبيق اليوم") : L(@"GREAT TO GET", @"يستحق التجربة")) : sec[@"kick"];
  c.last = (ip.item % 3 == 2) || ip.item == (NSInteger)[sec[@"items"] count] - 1;
  [c configure:sec[@"items"][ip.item]];
  return c;
}
- (UICollectionReusableView *)collectionView:(UICollectionView *)v viewForSupplementaryElementOfKind:(NSString *)kind atIndexPath:(NSIndexPath *)ip {
  HeaderView *h = [v dequeueReusableSupplementaryViewOfKind:kind withReuseIdentifier:@"hdr" forIndexPath:ip];
  NSDictionary *sec = _sections[ip.section];
  [h setTitle:sec[@"title"] small:[sec[@"small"] boolValue]];
  return h;
}
@end

#pragma mark - App

@interface StoreScene : UIResponder <UIWindowSceneDelegate>
@property(nonatomic, strong) UIWindow *window;
@end
@implementation StoreScene
static UINavigationController *Tab(NSString *key, NSString *title, NSString *symbol) {
  FeedVC *vc = [FeedVC new]; vc.key = key; vc.title = title;
  UINavigationController *nav = [[UINavigationController alloc] initWithRootViewController:vc];
  nav.navigationBar.prefersLargeTitles = YES;
  nav.tabBarItem = [[UITabBarItem alloc] initWithTitle:title image:[UIImage systemImageNamed:symbol] tag:0];
  return nav;
}
- (void)scene:(UIScene *)scene willConnectToSession:(UISceneSession *)session options:(UISceneConnectionOptions *)options {
  UITabBarController *tabs = [UITabBarController new];
  tabs.viewControllers = @[Tab(@"today", L(@"Today", @"اليوم"), @"doc.richtext"),
                           Tab(@"games", L(@"Games", @"الألعاب"), @"gamecontroller"),
                           Tab(@"apps", L(@"Apps", @"التطبيقات"), @"square.stack.3d.up"),
                           Tab(@"search", L(@"Search", @"بحث"), @"magnifyingglass")];
  UITabBarAppearance *ap = [UITabBarAppearance new];
  [ap configureWithDefaultBackground];
  ap.backgroundEffect = [UIBlurEffect effectWithStyle:UIBlurEffectStyleSystemChromeMaterial];
  tabs.tabBar.standardAppearance = ap; tabs.tabBar.scrollEdgeAppearance = ap;
  self.window = [[UIWindow alloc] initWithWindowScene:(UIWindowScene *)scene];
  self.window.rootViewController = tabs;
  [self.window makeKeyAndVisible];
  gWindow = self.window;
  [Store.shared reload];
}
- (void)sceneDidBecomeActive:(UIScene *)scene { if (!Store.shared.sections) [Store.shared reload]; }
- (void)sceneDidDisconnect:(UIScene *)scene { self.window = nil; }
@end

@interface StoreDelegate : UIResponder <UIApplicationDelegate>
@end
@implementation StoreDelegate
@end

int main(int argc, char **argv) {
  @autoreleasepool { return UIApplicationMain(argc, argv, nil, NSStringFromClass(StoreDelegate.class)); }
}
