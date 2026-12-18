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

#pragma mark - GET button

@interface GetButton : UIControl
- (void)setState:(NSString *)state progress:(float)progress;
@end
@implementation GetButton {
  UILabel *_label; CAShapeLayer *_track, *_ring, *_stop; NSString *_state;
}
- (instancetype)initWithFrame:(CGRect)f {
  if ((self = [super initWithFrame:f])) {
    self.backgroundColor = [UIColor colorWithRed:0.47 green:0.47 blue:0.52 alpha:0.18];
    _label = [UILabel new];
    _label.font = [UIFont systemFontOfSize:15 weight:UIFontWeightBold];
    _label.textColor = UIColor.systemBlueColor;
    _label.textAlignment = NSTextAlignmentCenter;
    [self addSubview:_label];
    _track = [CAShapeLayer layer]; _ring = [CAShapeLayer layer]; _stop = [CAShapeLayer layer];
    for (CAShapeLayer *l in @[_track, _ring]) { l.fillColor = nil; l.lineWidth = 2.5; [self.layer addSublayer:l]; }
    _track.strokeColor = [UIColor colorWithWhite:0.6 alpha:0.35].CGColor;
    _ring.strokeColor = UIColor.systemBlueColor.CGColor;
    _ring.lineCap = kCALineCapRound;
    _stop.fillColor = UIColor.systemBlueColor.CGColor;
    [self.layer addSublayer:_stop];
  }
  return self;
}
- (void)layoutSubviews {
  [super layoutSubviews];
  _label.frame = self.bounds;
  CGFloat d = MIN(self.bounds.size.height, 28) - 2;
  CGPoint c = CGPointMake(CGRectGetMidX(self.bounds), CGRectGetMidY(self.bounds));
  UIBezierPath *circle = [UIBezierPath bezierPathWithArcCenter:c radius:d / 2 startAngle:-M_PI_2 endAngle:M_PI * 1.5 clockwise:YES];
  _track.path = circle.CGPath; _ring.path = circle.CGPath;
  _ring.frame = _track.frame = self.bounds;
  _ring.frame = self.bounds;
  CGFloat q = d * 0.16;
  _stop.path = [UIBezierPath bezierPathWithRoundedRect:CGRectMake(c.x - q, c.y - q, q * 2, q * 2) cornerRadius:2].CGPath;
  [self setState:_state ?: @"get" progress:_ring.strokeEnd];
}
- (void)setState:(NSString *)state progress:(float)progress {
  _state = state;
  BOOL busy = [state isEqual:@"busy"];
  _label.hidden = busy;
  _track.hidden = _ring.hidden = _stop.hidden = !busy;
  self.backgroundColor = busy ? UIColor.clearColor : [UIColor colorWithRed:0.47 green:0.47 blue:0.52 alpha:0.18];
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

@interface BaseCell : UICollectionViewCell
@property(nonatomic, strong) NSDictionary *app;
@property(nonatomic, strong) GetButton *get;
- (void)configure:(NSDictionary *)app;
- (void)refreshState;
@end
@implementation BaseCell
- (instancetype)initWithFrame:(CGRect)f {
  if ((self = [super initWithFrame:f])) {
    _get = [[GetButton alloc] initWithFrame:CGRectMake(0, 0, 78, 30)];
    [_get addTarget:self action:@selector(tapped) forControlEvents:UIControlEventTouchUpInside];
    self.contentView.layer.cornerRadius = 20; self.contentView.layer.cornerCurve = kCACornerCurveContinuous;
    self.contentView.clipsToBounds = YES;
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

@interface AppCell : BaseCell
@end
@implementation AppCell {
  UIImageView *_icon; UILabel *_title, *_sub, *_stars; UIScrollView *_shots;
}
- (instancetype)initWithFrame:(CGRect)f {
  if ((self = [super initWithFrame:f])) {
    self.contentView.backgroundColor = UIColor.secondarySystemGroupedBackgroundColor;
    _icon = [UIImageView new]; _icon.layer.cornerRadius = 16; _icon.layer.cornerCurve = kCACornerCurveContinuous;
    _icon.clipsToBounds = YES; _icon.backgroundColor = UIColor.tertiarySystemFillColor;
    _title = [UILabel new]; _title.font = [UIFont systemFontOfSize:17 weight:UIFontWeightSemibold];
    _sub = [UILabel new]; _sub.font = [UIFont systemFontOfSize:13]; _sub.textColor = UIColor.secondaryLabelColor;
    _stars = [UILabel new]; _stars.font = [UIFont systemFontOfSize:12]; _stars.textColor = UIColor.systemOrangeColor;
    _shots = [UIScrollView new]; _shots.showsHorizontalScrollIndicator = NO;
    _shots.semanticContentAttribute = UISemanticContentAttributeForceLeftToRight;
    for (UIView *v in @[_icon, _title, _sub, _stars, _shots, self.get]) [self.contentView addSubview:v];
  }
  return self;
}
- (void)configure:(NSDictionary *)app {
  [super configure:app];
  [_icon loadURL:app[@"icon"]];
  _title.text = app[@"name"]; _sub.text = app[@"subtitle"]; _stars.text = Stars(app);
  for (UIView *v in [_shots.subviews copy]) [v removeFromSuperview];
  NSArray *urls = app[@"screenshots"];
  for (NSUInteger i = 0; i < MIN(urls.count, 5); i++) {
    UIImageView *v = [UIImageView new]; v.contentMode = UIViewContentModeScaleAspectFill; v.clipsToBounds = YES;
    v.layer.cornerRadius = 12; v.layer.cornerCurve = kCACornerCurveContinuous;
    v.layer.borderWidth = 0.5; v.layer.borderColor = [UIColor colorWithWhite:0.5 alpha:0.3].CGColor;
    v.backgroundColor = UIColor.tertiarySystemFillColor;
    [v loadURL:urls[i]]; [_shots addSubview:v];
  }
  [self setNeedsLayout];
}
- (void)layoutSubviews {
  [super layoutSubviews];
  CGFloat w = self.contentView.bounds.size.width, h = self.contentView.bounds.size.height;
  _icon.frame = Flip(CGRectMake(16, 16, 72, 72), w, self);
  CGFloat tx = 104, tw = w - tx - 16 - 78 - 12;
  _title.frame = Flip(CGRectMake(tx, 18, tw, 22), w, self);
  _sub.frame = Flip(CGRectMake(tx, 41, tw, 18), w, self);
  _stars.frame = Flip(CGRectMake(tx, 62, tw, 16), w, self);
  self.get.frame = Flip(CGRectMake(w - 16 - 78, 37, 78, 30), w, self);
  CGFloat top = 104, sh = MAX(0, h - top - 16);
  _shots.frame = CGRectMake(0, top, w, sh);
  CGFloat x = 16;
  for (UIView *v in _shots.subviews) { v.frame = CGRectMake(x, 0, sh * 0.62, sh); x += sh * 0.62 + 10; }
  _shots.contentSize = CGSizeMake(x + 6, sh);
}
@end

@interface HeroCell : BaseCell
@end
@implementation HeroCell {
  UIImageView *_art; CAGradientLayer *_shade; UILabel *_kicker, *_title, *_sub;
}
- (instancetype)initWithFrame:(CGRect)f {
  if ((self = [super initWithFrame:f])) {
    self.contentView.backgroundColor = UIColor.systemGray5Color;
    _art = [UIImageView new]; _art.contentMode = UIViewContentModeScaleAspectFill; _art.clipsToBounds = YES;
    _shade = [CAGradientLayer layer];
    _shade.colors = @[(id)[UIColor colorWithWhite:0 alpha:0].CGColor, (id)[UIColor colorWithWhite:0 alpha:0.72].CGColor];
    _kicker = [UILabel new]; _kicker.font = [UIFont systemFontOfSize:12 weight:UIFontWeightSemibold];
    _kicker.textColor = [UIColor colorWithWhite:1 alpha:0.8];
    _title = [UILabel new]; _title.font = [UIFont systemFontOfSize:28 weight:UIFontWeightBold]; _title.textColor = UIColor.whiteColor;
    _sub = [UILabel new]; _sub.font = [UIFont systemFontOfSize:14]; _sub.textColor = [UIColor colorWithWhite:1 alpha:0.85];
    [self.contentView addSubview:_art];
    [self.contentView.layer addSublayer:_shade];
    for (UIView *v in @[_kicker, _title, _sub, self.get]) [self.contentView addSubview:v];
  }
  return self;
}
- (void)configure:(NSDictionary *)app {
  [super configure:app];
  NSArray *shots = app[@"screenshots"];
  [_art loadURL:shots.count ? shots[0] : app[@"icon"]];
  _kicker.text = [app[@"subtitle"] uppercaseString]; _title.text = app[@"name"]; _sub.text = Stars(app);
}
- (void)layoutSubviews {
  [super layoutSubviews];
  CGFloat w = self.contentView.bounds.size.width, h = self.contentView.bounds.size.height;
  _art.frame = self.contentView.bounds;
  _shade.frame = CGRectMake(0, h * 0.35, w, h * 0.65);
  _kicker.frame = Flip(CGRectMake(20, h - 104, w - 40, 16), w, self);
  _title.frame = Flip(CGRectMake(20, h - 86, w - 40, 34), w, self);
  _sub.frame = Flip(CGRectMake(20, h - 48, w - 140, 20), w, self);
  self.get.frame = Flip(CGRectMake(w - 20 - 78, h - 52, 78, 30), w, self);
}
@end

#pragma mark - Feed

@interface FeedVC : UIViewController <UICollectionViewDataSource, UICollectionViewDelegateFlowLayout, UISearchResultsUpdating>
@property(nonatomic, copy) NSString *key;      // today | games | apps | search
@property(nonatomic) BOOL hero;
@end
@implementation FeedVC {
  UICollectionView *_grid; UILabel *_note; UIButton *_retry; NSArray *_found; NSTimer *_debounce;
}
- (void)viewDidLoad {
  [super viewDidLoad];
  self.view.backgroundColor = UIColor.systemGroupedBackgroundColor;
  UICollectionViewFlowLayout *layout = [UICollectionViewFlowLayout new];
  layout.minimumLineSpacing = 16; layout.minimumInteritemSpacing = 16;
  layout.sectionInset = UIEdgeInsetsMake(8, 20, 24, 20);
  _grid = [[UICollectionView alloc] initWithFrame:self.view.bounds collectionViewLayout:layout];
  _grid.autoresizingMask = UIViewAutoresizingFlexibleWidth | UIViewAutoresizingFlexibleHeight;
  _grid.backgroundColor = UIColor.clearColor;
  _grid.dataSource = self; _grid.delegate = self; _grid.alwaysBounceVertical = YES;
  [_grid registerClass:AppCell.class forCellWithReuseIdentifier:@"app"];
  [_grid registerClass:HeroCell.class forCellWithReuseIdentifier:@"hero"];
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
  // The list is read again only when it changed; a progress tick only repaints what is on screen.
  NSUInteger count = [self items].count;
  if ((NSInteger)count != [_grid numberOfItemsInSection:0]) [_grid reloadData];
  else for (BaseCell *c in _grid.visibleCells) {
    NSIndexPath *ip = [_grid indexPathForCell:c];
    NSArray *items = [self items];
    if (ip && ip.item < items.count) {
      if (![c.app[@"bundle"] isEqual:items[ip.item][@"bundle"]]) [c configure:items[ip.item]]; else [c refreshState];
    }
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
  if (!q.length) { _found = @[]; [self storeChanged]; return; }
  _debounce = [NSTimer scheduledTimerWithTimeInterval:0.45 repeats:NO block:^(NSTimer *t) {
    [Net get:@"/search" query:@{@"q": q} done:^(NSDictionary *json, NSString *err) {
      self->_found = json[@"apps"] ?: @[]; [self storeChanged];
    }];
  }];
}
- (NSInteger)collectionView:(UICollectionView *)v numberOfItemsInSection:(NSInteger)s { return [self items].count; }
- (UICollectionViewCell *)collectionView:(UICollectionView *)v cellForItemAtIndexPath:(NSIndexPath *)ip {
  BaseCell *c = [v dequeueReusableCellWithReuseIdentifier:self.hero ? @"hero" : @"app" forIndexPath:ip];
  [c configure:[self items][ip.item]];
  return c;
}
- (CGSize)collectionView:(UICollectionView *)v layout:(UICollectionViewLayout *)l sizeForItemAtIndexPath:(NSIndexPath *)ip {
  CGFloat w = v.bounds.size.width - 40;
  int cols = self.hero ? (w > 900 ? 2 : 1) : (w > 1100 ? 3 : (w > 700 ? 2 : 1));
  CGFloat cw = floor((w - 16 * (cols - 1)) / cols);
  return CGSizeMake(cw, self.hero ? MIN(cw * 0.72, 460) : 390);
}
@end

#pragma mark - App

@interface StoreScene : UIResponder <UIWindowSceneDelegate>
@property(nonatomic, strong) UIWindow *window;
@end
@implementation StoreScene
static UINavigationController *Tab(NSString *key, NSString *title, NSString *symbol, BOOL hero) {
  FeedVC *vc = [FeedVC new]; vc.key = key; vc.hero = hero; vc.title = title;
  UINavigationController *nav = [[UINavigationController alloc] initWithRootViewController:vc];
  nav.navigationBar.prefersLargeTitles = YES;
  nav.tabBarItem = [[UITabBarItem alloc] initWithTitle:title image:[UIImage systemImageNamed:symbol] tag:0];
  return nav;
}
- (void)scene:(UIScene *)scene willConnectToSession:(UISceneSession *)session options:(UISceneConnectionOptions *)options {
  UITabBarController *tabs = [UITabBarController new];
  tabs.viewControllers = @[Tab(@"today", L(@"Today", @"اليوم"), @"doc.richtext", YES),
                           Tab(@"games", L(@"Games", @"الألعاب"), @"gamecontroller", NO),
                           Tab(@"apps", L(@"Apps", @"التطبيقات"), @"square.stack.3d.up", NO),
                           Tab(@"search", L(@"Search", @"بحث"), @"magnifyingglass", NO)];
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
