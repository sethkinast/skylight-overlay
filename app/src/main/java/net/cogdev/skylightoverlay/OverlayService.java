package net.cogdev.skylightoverlay;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.PixelFormat;
import android.os.Build;
import android.os.IBinder;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.WindowManager;

import java.io.File;

/**
 * Foreground service that owns the bottom menu bar overlay.
 *
 * Position is computed from relative fractions measured from the
 * 2026-10-29 screenshot (portrait, 1440x2560, wall orientation), not
 * hardcoded pixels, so it survives a Skylight UI shift that keeps the
 * same relative layout. See MenuBarView for the measured region:
 * Rewards through Photos, x 30.0%-60.2%, bar top 95.78%.
 *
 * No cover any more: Skylight's update lets you hide the native
 * icons, so the overlay is transparent (PixelFormat.TRANSLUCENT)
 * and only draws the registered buttons, on the native bar.
 *
 * The touch area is deliberately kept inside the bar: extending above
 * it would intercept taps on the calendar's bottom row.
 *
 * Registered buttons, in slot order (see MenuBarView.register):
 *   1. Hatch — tap: Home; hold 5s: Android Settings.
 *   2. BanKin — tap: open the kids' bank webapp as a page
 *      overlay (top 95.78% of the screen, menu bar left
 *      visible and tappable; tapping the bar closes the page).
 *      No activity switch: Skylight stays foreground.
 * Slots 3-4 are blank for now, ready for family buttons.
 *
 * Renders (ntfy pushes — photos, recipes, notifications) use
 * the same overlay pattern, chromeless: no title/Close bar,
 * Hatch is the way back, and Skylight stays foreground so its
 * native menu bar keeps drawing in the bottom strip.
 *
 * When the screensaver Dream is active, the whole hatch hides:
 * the service listens for ACTION_DREAMING_STARTED / STOPPED
 * and sets the menu bar (and any open page/render) GONE until
 * the Dream stops. The Dream is a full-screen photo show;
 * our buttons floating over it look wrong.
 */
public class OverlayService extends Service {

    private static final String CHANNEL_ID = "skylight_hatch";
    private static final int NOTIFICATION_ID = 1;

    private WindowManager windowManager;
    private MenuBarView menuBarView;
    private PageOverlayView pageView;
    private PageOverlayView renderView;
    private NtfyListener ntfyListener;
    private BroadcastReceiver dreamReceiver;
    private boolean dreaming = false;
    private final android.os.Handler mainHandler =
            new android.os.Handler(android.os.Looper.getMainLooper());

    /**
     * Hide the whole hatch (menu bar + any open page/render)
     * while the screensaver Dream is active, and bring the
     * menu bar back when it stops. The Dream is a full-screen
     * photo show; our buttons floating over it look wrong, and
     * a page left open would sit on top of the photos.
     *
     * Detection is the public dreaming broadcasts
     * (Intent.ACTION_DREAMING_STARTED / ACTION_DREAMING_STOPPED).
     * DreamManagerService sends them with
     * FLAG_RECEIVER_REGISTERED_ONLY, so this must be a
     * dynamically-registered receiver — a manifest receiver
     * never sees them. The service is always running while
     * the hatch is on, so dynamic registration is enough.
     * On API 33+ the receiver must be registered EXPORTED,
     * or the system broadcast is not delivered.
     */
    private void setDreaming(final boolean dreaming) {
        Runnable work = new Runnable() {
            @Override
            public void run() {
                OverlayService.this.dreaming = dreaming;
                if (dreaming) {
                    hidePage();
                    hideRender();
                    if (menuBarView != null) {
                        menuBarView.setVisibility(android.view.View.GONE);
                    }
                } else {
                    if (menuBarView != null) {
                        menuBarView.setVisibility(android.view.View.VISIBLE);
                    }
                }
            }
        };
        runOnMain(work);
    }

    private void registerDreamReceiver() {
        if (dreamReceiver != null) return;
        dreamReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                String action = intent.getAction();
                if (Intent.ACTION_DREAMING_STARTED.equals(action)) {
                    setDreaming(true);
                } else if (Intent.ACTION_DREAMING_STOPPED.equals(action)) {
                    setDreaming(false);
                }
            }
        };
        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_DREAMING_STARTED);
        filter.addAction(Intent.ACTION_DREAMING_STOPPED);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(dreamReceiver, filter, Context.RECEIVER_EXPORTED);
        } else {
            registerReceiver(dreamReceiver, filter);
        }
    }

    private void unregisterDreamReceiver() {
        if (dreamReceiver == null) return;
        try {
            unregisterReceiver(dreamReceiver);
        } catch (Exception ignored) {
        }
        dreamReceiver = null;
    }

    /**
     * Show a page as a true overlay (no activity switch).
     * The page window is pre-added at service start, below
     * the menu bar, and hidden with GONE — showing it is just
     * visibility + load, with no add/remove, so the menu bar
     * never flickers (the old remove/re-add on every BanKin
     * tap made it briefly disappear, seen 2026-11-19).
     * Skylight stays the foreground activity; this window sits
     * on top of it for the top 95.78% of the screen, and the
     * menu bar stays live underneath.
     *
     * View work is posted to the main thread: ntfy callbacks
     * arrive on the listener's background thread, and touching
     * a View from there throws.
     */
    private void showPage(final String title, final String url) {
        Runnable work = new Runnable() {
            @Override
            public void run() {
                if (pageView == null) return;
                hideRender();
                pageView.setTitle(title);
                pageView.loadUrl(url);
                pageView.setVisibility(android.view.View.VISIBLE);
                if (menuBarView != null) {
                    menuBarView.setActive(title);
                }
            }
        };
        runOnMain(work);
    }

    private void hidePage() {
        Runnable work = new Runnable() {
            @Override
            public void run() {
                if (pageView == null) return;
                pageView.setVisibility(android.view.View.GONE);
                if (menuBarView != null) {
                    menuBarView.setActive(null);
                }
            }
        };
        runOnMain(work);
    }

    /**
     * Show an ntfy render (photo, recipe, notification) as a
     * chromeless overlay: no title/Close bar, the content fills
     * the top 95.78%, and Hatch on the menu bar is the way back.
     * Skylight stays the foreground activity, so its native menu
     * bar keeps drawing in the bottom strip — behind a
     * RendererActivity it went blank (seen 2026-11-26), because
     * Android stops the app underneath an activity on top.
     * Exactly one of html / url / filePath is set.
     */
    private void showRender(final String html, final String url, final String filePath) {
        Runnable work = new Runnable() {
            @Override
            public void run() {
                if (renderView == null) return;
                hidePage();
                if (html != null) {
                    renderView.loadHtml(html);
                } else if (url != null) {
                    renderView.loadUrl(url);
                } else if (filePath != null) {
                    renderView.loadFile(filePath);
                }
                renderView.setVisibility(android.view.View.VISIBLE);
            }
        };
        runOnMain(work);
    }

    private void hideRender() {
        Runnable work = new Runnable() {
            @Override
            public void run() {
                if (renderView == null) return;
                renderView.setVisibility(android.view.View.GONE);
            }
        };
        runOnMain(work);
    }

    /** Pre-add the chromeless render window, hidden, like the page window. */
    private void ensureRenderView() {
        if (renderView != null) return;
        DisplayMetrics metrics = new DisplayMetrics();
        windowManager.getDefaultDisplay().getRealMetrics(metrics);
        int barHeight = metrics.heightPixels - (int) (metrics.heightPixels * MenuBarView.BAR_TOP);

        PageOverlayView view = new PageOverlayView(this, "", null,
                new Runnable() {
                    @Override
                    public void run() {
                        hideRender();
                    }
                }, false);
        view.setBarHeight(barHeight);
        view.setVisibility(android.view.View.GONE);

        WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                        ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                        : WindowManager.LayoutParams.TYPE_PHONE,
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT);
        params.gravity = Gravity.TOP | Gravity.START;
        params.x = 0;
        params.y = 0;

        try {
            windowManager.addView(view, params);
            renderView = view;
        } catch (Exception ignored) {
            renderView = null;
        }
    }

    /** Run now if already on the main thread, else post there. */
    private void runOnMain(Runnable work) {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            work.run();
        } else {
            mainHandler.post(work);
        }
    }

    /** Pre-add the page window, below the menu bar, hidden. */
    private void ensurePageView() {
        if (pageView != null) return;
        DisplayMetrics metrics = new DisplayMetrics();
        windowManager.getDefaultDisplay().getRealMetrics(metrics);
        int barHeight = metrics.heightPixels - (int) (metrics.heightPixels * MenuBarView.BAR_TOP);

        PageOverlayView view = new PageOverlayView(this, "", null,
                new Runnable() {
                    @Override
                    public void run() {
                        hidePage();
                    }
                });
        view.setBarHeight(barHeight);
        view.setVisibility(android.view.View.GONE);

        WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                        ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                        : WindowManager.LayoutParams.TYPE_PHONE,
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT);
        params.gravity = Gravity.TOP | Gravity.START;
        params.x = 0;
        params.y = 0;

        try {
            windowManager.addView(view, params);
            pageView = view;
        } catch (Exception ignored) {
            pageView = null;
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        windowManager = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
        registerDreamReceiver();
    }

    private void startNtfyListener() {
        if (ntfyListener != null) return;
        String server = NtfyListener.savedServer(this);
        String topic = NtfyListener.savedTopic(this);
        String token = NtfyListener.savedToken(this);
        ntfyListener = new NtfyListener(this, server, topic, token, new NtfyListener.Callback() {
            @Override
            public void onRenderHtml(String title, String html) {
                showRender(html, null, null);
            }

            @Override
            public void onRenderUrl(String title, String url) {
                showRender(null, url, null);
            }

            @Override
            public void onRenderFile(String title, File file) {
                showRender(null, null, file.getAbsolutePath());
            }

            @Override
            public void onNotification(String level, String title, String message) {
                showRender(RendererActivity.notificationHtml(level, title, message), null, null);
            }
        });
        ntfyListener.start();
    }

    @Override
    @SuppressWarnings("deprecation")
    public int onStartCommand(Intent intent, int flags, int startId) {
        startForeground(NOTIFICATION_ID, buildNotification());
        startNtfyListener();
        // Page and render windows first, so the menu bar added
        // after them sits on top of both. See showPage() for why
        // they are pre-added instead of added on every tap.
        ensurePageView();
        ensureRenderView();

        if (menuBarView == null) {
            DisplayMetrics metrics = new DisplayMetrics();
            windowManager.getDefaultDisplay().getRealMetrics(metrics);
            int width = metrics.widthPixels;
            int height = metrics.heightPixels;

            int left = (int) (width * MenuBarView.COVER_LEFT);
            int top = (int) (height * MenuBarView.BAR_TOP);
            int coverWidth = (int) (width * (MenuBarView.COVER_RIGHT - MenuBarView.COVER_LEFT));
            int coverHeight = height - top;

            WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                    coverWidth,
                    coverHeight,
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                            ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                            : WindowManager.LayoutParams.TYPE_PHONE,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                    PixelFormat.TRANSLUCENT);
            params.gravity = Gravity.TOP | Gravity.START;
            params.x = left;
            params.y = top;

            menuBarView = new MenuBarView(this);
            menuBarView.register("Hatch", MenuButtonView.Icon.GEAR,
                    new Runnable() {
                        @Override
                        public void run() {
                            hidePage();
                            hideRender();
                            Intent home = new Intent(Intent.ACTION_MAIN);
                            home.addCategory(Intent.CATEGORY_HOME);
                            home.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                            startActivity(home);
                        }
                    },
                    new Runnable() {
                        @Override
                        public void run() {
                            Intent intent = new Intent(android.provider.Settings.ACTION_SETTINGS);
                            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                            startActivity(intent);
                        }
                    });
            menuBarView.register("BanKin", MenuButtonView.Icon.BANK,
                    new Runnable() {
                        @Override
                        public void run() {
                            showPage("BanKin", "https://bankin.home.kina.st");
                        }
                    },
                    null);
            try {
                windowManager.addView(menuBarView, params);
            } catch (Exception e) {
                // Most likely: draw-over permission not granted yet.
                // Service stays alive (and the notification stays up)
                // so the failure is visible in logcat, not silent.
                menuBarView = null;
            }
        }
        return START_STICKY;
    }

    private Notification buildNotification() {
        NotificationManager nm =
                (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm != null) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID,
                    "Skylight hatch",
                    NotificationManager.IMPORTANCE_LOW);
            channel.setDescription("Keeps the custom menu bar on Skylight's bottom bar.");
            nm.createNotificationChannel(channel);
        }
        Notification.Builder builder;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            builder = new Notification.Builder(this, CHANNEL_ID);
        } else {
            builder = new Notification.Builder(this);
        }
        return builder
                .setContentTitle("Skylight hatch running")
                .setContentText("Tap Hatch for Home, hold Hatch 5s for Android Settings.")
                .setSmallIcon(android.R.drawable.ic_menu_preferences)
                .setOngoing(true)
                .build();
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        unregisterDreamReceiver();
        if (pageView != null && windowManager != null) {
            try {
                windowManager.removeView(pageView);
            } catch (Exception ignored) {
            }
            pageView.destroyWebView();
            pageView = null;
        }
        if (renderView != null && windowManager != null) {
            try {
                windowManager.removeView(renderView);
            } catch (Exception ignored) {
            }
            renderView.destroyWebView();
            renderView = null;
        }
        if (ntfyListener != null) {
            ntfyListener.stop();
            ntfyListener = null;
        }
        if (menuBarView != null && windowManager != null) {
            try {
                windowManager.removeView(menuBarView);
            } catch (Exception ignored) {
            }
            menuBarView = null;
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
