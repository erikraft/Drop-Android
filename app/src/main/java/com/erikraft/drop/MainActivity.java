package com.erikraft.drop;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ActivityNotFoundException;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.os.SystemClock;
import android.util.Base64;
import android.util.Base64OutputStream;
import android.util.Log;
import android.util.Patterns;
import android.view.KeyEvent;
import android.view.Menu;
import android.view.MenuInflater;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.webkit.ConsoleMessage;
import android.webkit.CookieManager;
import android.webkit.PermissionRequest;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.RequiresApi;
import androidx.appcompat.app.ActionBar;
import androidx.appcompat.app.AppCompatDelegate;
import androidx.core.os.LocaleListCompat;
import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;
import androidx.core.content.FileProvider;
import androidx.core.splashscreen.SplashScreen;
import androidx.documentfile.provider.DocumentFile;
import androidx.preference.PreferenceManager;
import androidx.vectordrawable.graphics.drawable.Animatable2Compat;
import androidx.vectordrawable.graphics.drawable.AnimatedVectorDrawableCompat;
import androidx.webkit.WebSettingsCompat;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;

import com.anggrayudi.storage.callback.FileCallback;
import com.anggrayudi.storage.file.DocumentFileCompat;
import com.anggrayudi.storage.file.DocumentFileType;
import com.anggrayudi.storage.file.DocumentFileUtils;
import com.anggrayudi.storage.media.FileDescription;
import com.anggrayudi.storage.media.MediaFile;
import com.erikraft.drop.databinding.ActivityMainBinding;
import com.erikraft.drop.qr.QRTransferActivity;
import com.erikraft.drop.utils.DeviceUtils;
import com.erikraft.drop.utils.NetworkUtils;
import com.erikraft.drop.utils.Nullable;
import com.erikraft.drop.utils.ShareUtils;
import com.erikraft.drop.utils.StateHandler;
import com.erikraft.drop.utils.ZipUtils;
import com.google.android.material.internal.ToolbarUtils;
import com.google.android.material.snackbar.Snackbar;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends DropPipActivity {
    private static final int MY_PERMISSIONS_WRITE_EXTERNAL_STORAGE = 12321;

    private String baseURL;

    private ActivityMainBinding binding;
    public SharedPreferences prefs;

    public ValueCallback<Uri[]> uploadMessage;

    private final StateHandler state = new StateHandler(); // todo: view model instead?
    public boolean forceRefresh = false;
    public ObservableProperty<Boolean> transfer = new ObservableProperty<>(false); // todo: use view model
    public boolean onlyText = false;

    public final List<JavaScriptInterface.FileHeader> downloadFilesList = Collections.synchronizedList(new ArrayList<>());
    private boolean dialogVisible = false;
    private final Object pendingExternalShareLock = new Object();
    private PendingExternalShare pendingExternalShare = null;

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler handler = new Handler(Looper.getMainLooper());

    public Intent uploadIntent = null;

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override
        public void onReceive(final Context context, final Intent intent) {
            final boolean wasMobileData = binding.connectivityCard.getVisibility() == View.VISIBLE;
            final boolean wifiAvailable = NetworkUtils.isWiFi(intent.getParcelableExtra(WifiManager.EXTRA_NETWORK_INFO));
            prefs = PreferenceManager.getDefaultSharedPreferences(context);

            final boolean show = prefs.getBoolean(getString(R.string.pref_show_connectivity_card), true);
            if (show) {
                binding.connectivityCard.setVisibility(wifiAvailable ? View.GONE : View.VISIBLE);
            } else {
                binding.connectivityCard.setVisibility(View.GONE);
            }

            if (state.isCurrentlyOffline() || wasMobileData) {
                if (wifiAvailable) {
                    refreshWebsite();
                }
            }
        }
    };

    private final ActivityResultLauncher<Intent> openSettingsResultLauncher = registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
        if (result.getResultCode() == Activity.RESULT_OK) {
            setResult(Activity.RESULT_OK);
            recreate();
        }
    });

    private final ActivityResultLauncher<Intent> selectFilesResultLauncher = registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
        if (result.getResultCode() == RESULT_OK) {
            uploadFromIntent(result.getData());
        } else if (uploadMessage != null) {
            uploadMessage.onReceiveValue(null);
            uploadMessage = null;
        }
    });

    private final ActivityResultLauncher<String> permissionLauncher = registerForActivityResult(new ActivityResultContracts.RequestPermission(), result -> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            prefs.edit().putBoolean(getString(R.string.pref_notifications), ContextCompat.checkSelfPermission(MainActivity.this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED);
        }
    });

    private PermissionRequest pendingPermissionRequest = null;
    private Runnable pendingCameraAction = null;

    private final ActivityResultLauncher<String> cameraPermissionLauncher = registerForActivityResult(new ActivityResultContracts.RequestPermission(), result -> {
        if (pendingPermissionRequest != null) {
            if (result) {
                pendingPermissionRequest.grant(new String[]{PermissionRequest.RESOURCE_VIDEO_CAPTURE});
            } else {
                pendingPermissionRequest.deny();
            }
            pendingPermissionRequest = null;
        }
        if (pendingCameraAction != null) {
            final Runnable action = pendingCameraAction;
            pendingCameraAction = null;
            if (result) {
                action.run();
            } else if (binding != null) {
                Snackbar.make(binding.getRoot(), R.string.camera_permission_required, Snackbar.LENGTH_LONG).show();
            }
        }
    });

    private final ActivityResultLauncher<String> microphonePermissionLauncher = registerForActivityResult(new ActivityResultContracts.RequestPermission(), result -> {
        if (pendingPermissionRequest != null) {
            if (result) {
                pendingPermissionRequest.grant(new String[]{PermissionRequest.RESOURCE_AUDIO_CAPTURE});
            } else {
                pendingPermissionRequest.deny();
            }
            pendingPermissionRequest = null;
        }
    });

    private final OnBackPressedCallback onBackpressedCallback = new OnBackPressedCallback(false) {
        @Override
        public void handleOnBackPressed() {
            if (binding.webview.getUrl() != null && binding.webview.getUrl().endsWith("#about")) {
                binding.webview.loadUrl(getAndroidWebAppUrl() + "#", getWebViewRequestHeaders());
            } else if (dialogVisible) {
                binding.webview.loadUrl(JavaScriptInterface.getAssetsJS(MainActivity.this, "closeDialogs.js"));
            }
            setDialogVisible(false);
        }
    };


    @RequiresApi(api = Build.VERSION_CODES.M)
    @SuppressLint({"SetJavaScriptEnabled", "ClickableViewAccessibility", "RestrictedApi"})
    @Override
    protected void onCreate(final Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        SplashScreen.installSplashScreen(this);


        SnapdropApplication.setAppTheme(this);
        supportRequestWindowFeature(Window.FEATURE_NO_TITLE);

        prefs = PreferenceManager.getDefaultSharedPreferences(this);

        baseURL = prefs.getString(getString(R.string.pref_baseurl), null);

        if (prefs.getBoolean(getString(R.string.pref_first_use), true) || baseURL == null) {
            OnboardingActivity.launchOnboarding(this);
            return; // all this doesn't make sense if we have no base URL
        }

        if (baseURL.startsWith("https://snapdrop.net")) {
            openSettingsResultLauncher.launch(OnboardingActivity.getServerSelectionIntent(this));
        }

        transfer.setOnChangedListener(transferActive -> runOnUiThread(this::applyKeepScreenOnPreference));
        applyKeepScreenOnPreference();

        getOnBackPressedDispatcher().addCallback(this, onBackpressedCallback);

        binding = ActivityMainBinding.inflate(getLayoutInflater());
        setContentView(binding.getRoot());

        binding.connectivityTextview.setText(isPairDrop() ? R.string.error_network_no_wifi : R.string.error_network);
        configureForLargeScreensIfNecessary();
        binding.retryButton.setOnClickListener(v -> {
            binding.noConnectionScreen.setVisibility(View.GONE);
            refreshWebsite();
        });
        binding.urlChangeButton.setOnClickListener(v -> openSettingsResultLauncher.launch(OnboardingActivity.getServerSelectionIntent(this)));

        setSupportActionBar(binding.toolbar);
        setTitle(null);

        final ActionBar actionbar = getSupportActionBar();
        if (actionbar != null) {
            actionbar.setSubtitle(baseURL);
            Nullable.of(ToolbarUtils.getSubtitleTextView(binding.toolbar)).ifNotNull(tv -> tv.setOnClickListener(v -> openSettingsResultLauncher.launch(OnboardingActivity.getServerSelectionIntent(this))));
            actionbar.setHomeAsUpIndicator(R.drawable.ic_launcher_actionbar);
            actionbar.setHomeActionContentDescription(R.string.home_as_up_indicator_about);
            actionbar.setDisplayHomeAsUpEnabled(true);
        }

        final WebSettings webSettings = binding.webview.getSettings();
        webSettings.setUseWideViewPort(true);
        webSettings.setLoadWithOverviewMode(true);
        webSettings.setDatabaseEnabled(true);
        webSettings.setJavaScriptEnabled(true);
        webSettings.setDomStorageEnabled(true);
        webSettings.setAllowContentAccess(true);
        webSettings.setAllowFileAccess(false);
        webSettings.setSupportMultipleWindows(true);
        if (prefs.contains(getString(R.string.pref_device_name))) {
            // Fake to user argent to be able to inject a custom string into the Snapdrop device name
            webSettings.setUserAgentString("Mozilla/5.0 (Linux; Android " + Build.VERSION.RELEASE + "; Build/HUAWEI" + prefs.getString(getString(R.string.pref_device_name), getString(R.string.app_name)) + ") Version/" + BuildConfig.VERSION_NAME + (isTablet(this) ? " Tablet " : " Mobile ") + "Safari/537.36");
        }
        configureNativeBridge();
        binding.webview.setWebChromeClient(new MyWebChromeClient());
        binding.webview.setWebViewClient(new CustomWebViewClient());

        // Allow webContentsDebugging if APK was build as debuggable
        if (0 != (getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE)) {
            WebView.setWebContentsDebuggingEnabled(true);
        }

        if (SnapdropApplication.isDarkTheme(this) && WebViewFeature.isFeatureSupported(WebViewFeature.FORCE_DARK)) {
            WebSettingsCompat.setForceDark(binding.webview.getSettings(), SnapdropApplication.isDarkTheme(this) ? WebSettingsCompat.FORCE_DARK_ON : WebSettingsCompat.FORCE_DARK_OFF);
        }

        CookieManager.getInstance().setAcceptThirdPartyCookies(binding.webview, false);

        binding.webview.setDownloadListener((url, userAgent, contentDisposition, mimetype, contentLength) -> {
            Log.d("download listener", "search file of size " + contentLength);
            synchronized (downloadFilesList) {
                final Iterator<JavaScriptInterface.FileHeader> iterator = downloadFilesList.iterator();
                while (iterator.hasNext()) {
                    final JavaScriptInterface.FileHeader file = iterator.next();
                    Log.d("download listener", file.toString());
                    copyTempToDownloads(file);
                    iterator.remove();
                }
            }
        });

        binding.webview.setLongClickable(true);
        binding.webview.setOnLongClickListener(view -> {
            final WebView.HitTestResult hitTestResult = ((WebView) view).getHitTestResult();
            if (hitTestResult.getExtra() == null || !Patterns.WEB_URL.matcher(hitTestResult.getExtra()).matches()) {
                return false;
            }
            ShareUtils.shareUrl(this, hitTestResult.getExtra());
            return true;
        });

        refreshWebsite();
        onNewIntent(getIntent());

        if ((Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q)
                && (ContextCompat.checkSelfPermission(MainActivity.this, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED)) {
            requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, MY_PERMISSIONS_WRITE_EXTERNAL_STORAGE);
        }

        binding.pullToRefresh.setOnRefreshListener(() -> {
            binding.noConnectionScreen.setVisibility(View.GONE);
            refreshWebsite(true);
        });

        final AnimatedVectorDrawableCompat loadAnimationDrawable = AnimatedVectorDrawableCompat.create(this, R.drawable.snapdrop_anim);
        binding.loadAnimator.setImageDrawable(loadAnimationDrawable);
        loadAnimationDrawable.registerAnimationCallback(new Animatable2Compat.AnimationCallback() {
            @Override
            public void onAnimationEnd(final Drawable drawable) {
                binding.loadAnimator.post(loadAnimationDrawable::start);
            }
        });
        loadAnimationDrawable.start();

    }

    private void configureNativeBridge() {
        final String originRule = WebViewOriginPolicy.getOriginRule(baseURL);
        if (originRule == null || !WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            Log.e("WebView", "Origin-scoped native bridge is unavailable; native WebView integration disabled");
            return;
        }

        final String token = UUID.randomUUID().toString();
        final String bootstrap = JavaScriptInterface.getAssetsJS(this, "bridge-bootstrap.js");
        if (bootstrap == null || !bootstrap.startsWith("javascript:")) {
            Log.e("WebView", "Unable to load the origin-scoped native bridge bootstrap");
            return;
        }

        final String script = bootstrap.substring("javascript:".length())
                .replace("__ERIKRAFT_BRIDGE_TOKEN__", JSONObject.quote(token));
        binding.webview.addJavascriptInterface(
                new OriginScopedJavaScriptInterface(new JavaScriptInterface(this), token),
                "__ErikrafTdropAndroidNative"
        );
        try {
            WebViewCompat.addDocumentStartJavaScript(
                    binding.webview,
                    script,
                    Collections.singleton(originRule)
            );
        } catch (RuntimeException e) {
            binding.webview.removeJavascriptInterface("__ErikrafTdropAndroidNative");
            Log.e("WebView", "Unable to register the origin-scoped native bridge", e);
        }
    }

    private void configureForLargeScreensIfNecessary() {
        if (!DeviceUtils.isTvOrXr(this)) {
            return;
        }

        binding.pullToRefresh.setEnabled(false);
        binding.pullToRefresh.setNestedScrollingEnabled(false);
        binding.pullToRefresh.setFocusable(false);
        binding.pullToRefresh.setFocusableInTouchMode(false);
        binding.pullToRefresh.setDescendantFocusability(ViewGroup.FOCUS_AFTER_DESCENDANTS);

        binding.toolbar.setFocusable(false);
        binding.toolbar.setFocusableInTouchMode(false);

        binding.webview.setVerticalScrollBarEnabled(true);
        binding.webview.setScrollbarFadingEnabled(false);
        binding.webview.setScrollBarStyle(View.SCROLLBARS_OUTSIDE_OVERLAY);
        binding.webview.setFocusable(true);
        binding.webview.setFocusableInTouchMode(true);
        binding.webview.requestFocus();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            binding.webview.setDefaultFocusHighlightEnabled(true);
        }

        binding.webview.setOnKeyListener((v, keyCode, event) -> {
            if (event.getAction() != KeyEvent.ACTION_DOWN) {
                return false;
            }

            if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN || keyCode == KeyEvent.KEYCODE_PAGE_DOWN) {
                binding.webview.pageDown(false);
                return true;
            } else if (keyCode == KeyEvent.KEYCODE_DPAD_UP || keyCode == KeyEvent.KEYCODE_PAGE_UP) {
                binding.webview.pageUp(false);
                return true;
            }
            return false;
        });
    }

    private boolean isPairDrop() {
        return baseURL != null && baseURL.startsWith(getString(R.string.onboarding_server_pairdrop));
    }

    @Override
    public boolean onCreateOptionsMenu(final Menu menu) {
        final MenuInflater inflater = getMenuInflater();
        inflater.inflate(R.menu.actionbar, menu);
        return true;
    }

    @Override
    public boolean onPrepareOptionsMenu(final Menu menu) {
        // file not added to download manager for android 7 and below, so this doesn't make sense (see #219)
        menu.findItem(R.id.menu_view_downloads).setVisible(Build.VERSION.SDK_INT >= Build.VERSION_CODES.O);
        return super.onPrepareOptionsMenu(menu);
    }

    /**
     * Routes toolbar actions to their corresponding screens and website features.
     *
     * @param item selected toolbar menu item
     * @return true when the selected item was handled
     */
    @Override
    public boolean onOptionsItemSelected(@NonNull final MenuItem item) {
        if (item.getItemId() == android.R.id.home) {
            toggleAbout();
            return true;
        } else if (item.getItemId() == R.id.menu_onion_transfer) {
            startActivity(new Intent(this, OnionTransferActivity.class));
            return true;
        } else if (item.getItemId() == R.id.menu_scan_qr) {
            runWithCameraPermission(this::openWebsiteQrScanner);
            return true;
        } else if (item.getItemId() == R.id.menu_receive_animated_qr) {
            final Intent intent = new Intent(this, QRTransferActivity.class);
            intent.putExtra(QRTransferActivity.EXTRA_MODE, "receive");
            runWithCameraPermission(() -> startActivity(intent));
            return true;
        } else if (item.getItemId() == R.id.menu_settings) {
            final Intent browserIntent = new Intent(MainActivity.this, SettingsActivity.class);
            openSettingsResultLauncher.launch(browserIntent);
            return true;
        } else if (item.getItemId() == R.id.menu_view_downloads) {
            startActivity(new Intent(this, FileBrowserActivity.class));
            return true;
        }
        return super.onOptionsItemSelected(item);
    }

    private void runWithCameraPermission(final Runnable action) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            action.run();
            return;
        }
        pendingCameraAction = action;
        cameraPermissionLauncher.launch(Manifest.permission.CAMERA);
    }

    /**
     * Opens the pairing QR scanner already implemented by the ErikrafT Drop website.
     * Camera access is granted by MyWebChromeClient through the existing Android permission flow.
     */
    private void openWebsiteQrScanner() {
        if (binding == null || binding.webview == null) return;

        final String script = "(function(){"
                + "var app=window.erikrafTdrop;"
                + "if(app&&app.qrScannerDialog&&typeof app.qrScannerDialog.openScanner==='function'){"
                + "app.qrScannerDialog.openScanner();return 'opened';}"
                + "return 'unavailable';"
                + "})()";

        binding.webview.evaluateJavascript(script, result -> {
            if (!"\"opened\"".equals(result)) {
                Snackbar.make(binding.getRoot(), R.string.qr_scan_not_ready, Snackbar.LENGTH_SHORT).show();
            }
        });
    }

    private void toggleAbout() {
        if (binding.webview.getUrl() != null && binding.webview.getUrl().endsWith("#about")) {
            binding.webview.loadUrl(getAndroidWebAppUrl() + "#", getWebViewRequestHeaders());
            setDialogVisible(false);
        } else {
            binding.webview.loadUrl(getAndroidWebAppUrl() + "#about", getWebViewRequestHeaders());
            setDialogVisible(true);
        }
    }

    public void showMentionNotification(final String title, final String body) {
        if (prefs == null || !prefs.getBoolean(getString(R.string.pref_notifications), true)) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            return;
        }

        final String channelId = "CHAT_MENTIONS";
        final NotificationManager manager = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager == null) return;

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            final NotificationChannel channel = new NotificationChannel(
                    channelId,
                    "Menções no chat",
                    NotificationManager.IMPORTANCE_HIGH
            );
            manager.createNotificationChannel(channel);
        }

        final Intent intent = new Intent(this, MainActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        final PendingIntent pendingIntent = PendingIntent.getActivity(
                this,
                4101,
                intent,
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                        ? PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
                        : PendingIntent.FLAG_UPDATE_CURRENT
        );

        final Notification notification = new NotificationCompat.Builder(this, channelId)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(title == null || title.isEmpty() ? "Nova menção" : title)
                .setContentText(body == null ? "" : body)
                .setContentIntent(pendingIntent)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .build();

        manager.notify((int) (SystemClock.uptimeMillis() & 0x7fffffff), notification);
    }

    public void requestExternalShare(final String fileName, final String mimeType, final String target) {
        final String safeTarget = "instagram-story".equals(target) || "instagram".equals(target) ? target : null;
        if (safeTarget == null || fileName == null || fileName.isEmpty()) return;

        final String safeName = JavaScriptInterface.sanitizeDownloadName(fileName);
        final String safeMime = mimeType == null || mimeType.isEmpty() ? "application/octet-stream" : mimeType;
        final PendingExternalShare request = new PendingExternalShare(safeName, safeMime, safeTarget);
        synchronized (pendingExternalShareLock) {
            pendingExternalShare = request;
        }
        Log.d("DropAndroidShare", "External share requested: " + safeTarget + " / " + safeName);
    }

    public void setDialogVisible(final boolean visible) {
        this.dialogVisible = visible;
        onBackpressedCallback.setEnabled(dialogVisible);
    }

    private String getAndroidWebAppUrl() {
        try {
            final Uri uri = Uri.parse(baseURL);
            if ("android".equals(uri.getQueryParameter("client_type"))) return baseURL;
            return uri.buildUpon().appendQueryParameter("client_type", "android").build().toString();
        } catch (Exception e) {
            Log.w("ErikrafTdropAndroid", "Could not append Android client type", e);
            return baseURL;
        }
    }

    /**
     * Pass the selected Android app locale to the website's initial HTTP request.
     * JavaScript locale synchronization remains authoritative for site translations.
     */
    private Map<String, String> getWebViewRequestHeaders() {
        String languageTags = AppCompatDelegate.getApplicationLocales().toLanguageTags();
        if (languageTags == null || languageTags.trim().isEmpty()) {
            languageTags = LocaleListCompat.getDefault().toLanguageTags();
        }
        if (languageTags == null || languageTags.trim().isEmpty()) {
            languageTags = Locale.getDefault().toLanguageTag();
        }

        final Map<String, String> headers = new LinkedHashMap<>();
        if (languageTags != null && !languageTags.trim().isEmpty()) {
            headers.put("Accept-Language", languageTags);
        }
        return headers;
    }

    private void refreshWebsite(final boolean pulled) {
        Log.w("ErikrafTdropAndroid", "refresh triggered");
        if (NetworkUtils.isInternetAvailable() && !transfer.get() && !dialogVisible || forceRefresh) {
            final Runnable load = () -> {
                binding.connectivityCard.setVisibility(NetworkUtils.isWifiAvailable() ? View.GONE : View.VISIBLE);
                binding.webview.loadUrl(getAndroidWebAppUrl(), getWebViewRequestHeaders());
                forceRefresh = false;
                binding.webview.animate().alpha(0).start();
            };
            TorController.configureWebViewProxyForUrl(this, baseURL, load);
        } else if (transfer.get() || dialogVisible) {
            binding.pullToRefresh.setRefreshing(false);
            forceRefresh = pulled;
        } else {
            binding.pullToRefresh.setRefreshing(false);
            state.setCurrentlyLoading(false);
            showScreenNoConnection(true);
        }
    }

    private void refreshWebsite() {
        refreshWebsite(false);
    }

    private void showScreenNoConnection(final boolean offline) {
        state.setCurrentlyLoading(false);
        state.setCurrentlyOffline(true);
        binding.noConnectionScreen.setVisibility(View.VISIBLE);
        binding.urlChangeButton.setVisibility(offline ? View.GONE : View.VISIBLE);
        binding.noConnectionTextview.setText(offline ? R.string.error_network_offline : R.string.error_server_not_reachable);
    }

    public static boolean isTablet(final Context ctx) {
        return (ctx.getResources().getConfiguration().screenLayout & Configuration.SCREENLAYOUT_SIZE_MASK) >= Configuration.SCREENLAYOUT_SIZE_LARGE;
    }

    @Override
    protected void onNewIntent(final Intent intent) {
        if (intent == null) {
            return;
        }

        if ((Intent.ACTION_SEND.equals(intent.getAction()) || Intent.ACTION_SEND_MULTIPLE.equals(intent.getAction()) || Intent.ACTION_PROCESS_TEXT.equals(intent.getAction())) && intent.getType() != null) {
            uploadIntent = intent;

            binding.webview.clearFocus(); // remove potential text selections

            final String clipText = getTextFromUploadIntent();

            if (!isPairDrop()) {
                final Snackbar snackbar = Snackbar
                        .make(binding.pullToRefresh, clipText.isEmpty() ? (Intent.ACTION_SEND_MULTIPLE.equals(intent.getAction()) ? R.string.intent_files : R.string.intent_file) : R.string.intent_content, Snackbar.LENGTH_INDEFINITE)
                        .setAction(android.R.string.cancel, button -> resetUploadIntent());
                snackbar.show();
            }

            onlyText = true;
            final Uri[] results = getUploadFromIntentUris(intent);
            if (results != null) {
                for (Uri uri : results) {
                    if (uri != null) {
                        onlyText = false;
                        break;
                    }
                }
            }

            if (onlyText) {
                binding.webview.evaluateJavascript(JavaScriptInterface.getSendTextDialogWithPreInsertedString(clipText), null);
            }

        } else if (Intent.ACTION_VIEW.equals(intent.getAction()) && intent.getData() != null
                && baseURL != null) {
            final String targetUrl = intent.getDataString();
            if (WebViewOriginPolicy.isAllowed(baseURL, targetUrl)) {
                binding.webview.loadUrl(targetUrl, getWebViewRequestHeaders()); // e.g. pairing URL
            } else {
                openExternalUrl(targetUrl);
            }
        } else {
            super.onNewIntent(intent);
        }
    }

    public void resetUploadIntent() {
        uploadIntent = null;
        onlyText = false;
    }

    @Override
    public void onResume() {
        super.onResume();
        applyKeepScreenOnPreference();
        syncWebViewLocale();

        final IntentFilter intentFilter = new IntentFilter();
        intentFilter.addAction(WifiManager.NETWORK_STATE_CHANGED_ACTION);
        registerReceiver(receiver, intentFilter);
    }


    private void syncWebViewLocale() {
        if (binding == null || binding.webview == null) return;
        // The website's Localization class and its first translation request can still
        // be initializing when init.js completes. Retry briefly instead of silently
        // leaving the WebView in its previous localStorage locale.
        final String script = "(function syncNativeLocale(attempt){" +
                "try{" +
                "var b=window.ErikrafTdropAndroid;" +
                "var L=(typeof Localization!=='undefined')?Localization:null;" +
                "if(!b||typeof b.getPreferredWebsiteLocale!=='function'||!L||typeof L.setTranslation!=='function'||typeof L.localeIsSupported!=='function'){" +
                "if(attempt<40){setTimeout(function(){syncNativeLocale(attempt+1);},100);}return;}" +
                "var lang=b.getPreferredWebsiteLocale()||'';" +
                "var target=(lang&&L.localeIsSupported(lang))?lang:L.systemLocale;" +
                "var stored=localStorage.getItem('language_code')||'';" +
                "var current=(typeof L.getLocale==='function')?L.getLocale():'';" +
                "if(target===L.systemLocale&&!lang){localStorage.removeItem('language_code');}else{localStorage.setItem('language_code',target);}" +
                "if(current===target&&stored===(target===L.systemLocale&&!lang?'':target))return;" +
                "Promise.resolve(L.setTranslation(target)).then(function(ok){if(!ok)console.warn('[ErikrafT Drop] WebView locale was not applied:',target);});" +
                "}catch(e){console.warn('[ErikrafT Drop] WebView locale sync failed',e);}" +
                "})(0);";
        binding.webview.evaluateJavascript(script, null);
    }

    static boolean shouldKeepScreenOn(final SharedPreferences prefs, final String key) {
        return prefs.getBoolean(key, true);
    }

    void applyKeepScreenOnPreference() {
        if (prefs == null) return;
        final boolean keepScreenOn = shouldKeepScreenOn(prefs, getString(R.string.pref_switch_keep_on));
        if (keepScreenOn) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } else {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
    }

    @Override
    public void onRestart() {
        super.onRestart();
        baseURL = prefs.getString(getString(R.string.pref_baseurl), null);
        final ActionBar actionbar = getSupportActionBar();
        if (actionbar != null) {
            actionbar.setSubtitle(baseURL);
        }
        if (binding.webview.getUrl() == null || !binding.webview.getUrl().startsWith(baseURL)) {
            refreshWebsite();
        }
    }

    @Override
    protected void onStop() {
        super.onStop();
        try {
            unregisterReceiver(receiver);
        } catch (IllegalArgumentException ignored) {
            Log.w("MainActivity.onStop", "No BroadcastReceiver registered");
        }
        final boolean inPictureInPictureMode = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                && isInPictureInPictureMode();
        if (!inPictureInPictureMode && !transfer.get() && !dialogVisible && uploadMessage == null) {
            binding.webview.loadUrl("about:blank");
        }
    }

    @Override
    protected void onDestroy() {
        if (binding != null) {
            binding.webview.loadUrl("about:blank");
        }
        CookieManager.getInstance().flush();
        TorController.shutdown(this);
        super.onDestroy();
    }

    private void uploadFromIntent(final Intent intent) {
        if (uploadMessage != null) {
            uploadMessage.onReceiveValue(getUploadFromIntentUris(intent));
            uploadMessage = null;
        }
    }

    private Uri[] getUploadFromIntentUris(final Intent intent) {
        if (intent == null) {
            return null;
        }

        Uri[] results = null;
        try {
            final String dataString = intent.getDataString();
            final ClipData clipData = intent.getClipData();
            if (clipData != null) {
                results = new Uri[clipData.getItemCount()];
                for (int i = 0; i < clipData.getItemCount(); i++) {
                    final ClipData.Item item = clipData.getItemAt(i);
                    results[i] = item.getUri();
                }
            }
            if (dataString != null) {
                results = new Uri[]{Uri.parse(dataString)};
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
        return results;
    }

    public String getTextFromUploadIntent() {
        final StringBuilder result = new StringBuilder();
        if (uploadIntent != null) {

            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M && uploadIntent.hasExtra(Intent.EXTRA_PROCESS_TEXT)) {
                result.append(uploadIntent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT));
            }

            final ClipData clip = uploadIntent.getClipData();
            if (clip != null && clip.getItemCount() > 0) {
                for (int i = 0; i < clip.getItemCount(); i++) {
                    final ClipData.Item item = clip.getItemAt(i);
                    if (item.getText() != null) {
                        result.append(item.getText()).append(" ");
                    }
                }
            }
        }
        return result.toString().trim();
    }


    class MyWebChromeClient extends WebChromeClient {

        @Override
        public void onPermissionRequest(final PermissionRequest request) {
            if (request == null || request.getOrigin() == null
                    || !WebViewOriginPolicy.isAllowed(baseURL, request.getOrigin().toString())) {
                Log.w("WebView", "Blocked media permission request from an untrusted origin.");
                if (request != null) request.deny();
                return;
            }

            for (String resource : request.getResources()) {
                if (PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(resource)) {
                    if (ContextCompat.checkSelfPermission(MainActivity.this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                        request.grant(new String[]{PermissionRequest.RESOURCE_VIDEO_CAPTURE});
                    } else {
                        pendingPermissionRequest = request;
                        cameraPermissionLauncher.launch(Manifest.permission.CAMERA);
                    }
                    return;
                }
                if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(resource)) {
                    if (ContextCompat.checkSelfPermission(MainActivity.this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                        request.grant(new String[]{PermissionRequest.RESOURCE_AUDIO_CAPTURE});
                    } else {
                        pendingPermissionRequest = request;
                        microphonePermissionLauncher.launch(Manifest.permission.RECORD_AUDIO);
                    }
                    return;
                }
            }
            request.deny();
        }

        public boolean onShowFileChooser(final WebView mWebView, final ValueCallback<Uri[]> filePathCallback, final FileChooserParams fileChooserParams) {
            if (uploadMessage != null) {
                uploadMessage.onReceiveValue(null);
                uploadMessage = null;
            }

            uploadMessage = filePathCallback;

            if (uploadIntent != null) {
                try {
                    uploadFromIntent(uploadIntent);
                    return true;
                } catch (Exception e) {
                    // pass - can happen, when a text is selected for sharing instead of a file
                }
            }


            final Intent intent = fileChooserParams.createIntent();
            intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            try {
                selectFilesResultLauncher.launch(intent);
            } catch (ActivityNotFoundException e) {
                uploadMessage = null;
                Snackbar.make(binding.pullToRefresh, R.string.error_filechooser, Snackbar.LENGTH_LONG).show();
                return false;
            }
            return true;
        }

        @Override
        public boolean onCreateWindow(final WebView view, final boolean dialog, final boolean userGesture, final Message resultMsg) {
            final String url = view.getHitTestResult().getExtra();
            try {
                startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
            } catch (ActivityNotFoundException e) {
                Snackbar.make(binding.pullToRefresh, R.string.err_no_browser, Snackbar.LENGTH_SHORT).show();
                resetUploadIntent(); // the snackbar will dismiss the "files are selected" message, therefore also reset the upload intent.
            }
            return false;
        }

        @Override
        public boolean onConsoleMessage(final ConsoleMessage consoleMessage) {
            final String message = consoleMessage.sourceId() + ":"
                    + consoleMessage.lineNumber() + " — " + consoleMessage.message();
            if (consoleMessage.messageLevel().equals(ConsoleMessage.MessageLevel.ERROR)) {
                Log.e("WebViewConsole", message);
            } else if (consoleMessage.messageLevel().equals(ConsoleMessage.MessageLevel.WARNING)) {
                Log.w("WebViewConsole", message);
            } else {
                Log.d("WebViewConsole", message);
            }
            return true;
        }

        @Override
        public void onProgressChanged(final WebView view, final int newProgress) {
            super.onProgressChanged(view, newProgress);
            state.setLoadProgress(newProgress);
        }
    }

    private void openExternalUrl(final String targetUrl) {
        final Uri uri = Uri.parse(targetUrl);
        final String scheme = uri.getScheme();
        if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
            Log.w("WebView", "Blocked unsupported external URL scheme");
            return;
        }

        try {
            startActivity(new Intent(Intent.ACTION_VIEW, uri));
        } catch (ActivityNotFoundException e) {
            Log.w("WebView", "No browser available for external URL", e);
        }
    }

    private class CustomWebViewClient extends WebViewClient {

        @Override
        public boolean shouldOverrideUrlLoading(final WebView view, final WebResourceRequest request) {
            final String targetUrl = request.getUrl().toString();
            if (WebViewOriginPolicy.isAllowed(baseURL, targetUrl)) return false;

            // External links opened by an explicit user gesture stay outside the
            // WebView, where the native JavaScript bridge is not exposed.
            if (request.isForMainFrame() && request.hasGesture()) {
                openExternalUrl(targetUrl);
            } else {
                Log.w("WebView", "Blocked cross-origin WebView navigation");
            }
            return true;
        }

        @Override
        public boolean shouldOverrideUrlLoading(final WebView view, final String url) {
            return !WebViewOriginPolicy.isAllowed(baseURL, url);
        }

        @Override
        public void onPageFinished(final WebView view, final String url) {

            state.setCurrentlyLoading(false);
            binding.pullToRefresh.setRefreshing(false);

            if (WebViewOriginPolicy.isAllowed(baseURL, url)) {
                Log.w("WebView", "refresh finished, init snapdrop...");
                state.setCurrentlyOffline(false);
                initSnapdrop();
            } else {
                binding.webview.animate().alpha(1).start();
                Log.w("WebView", "finished loading " + url);
            }

            super.onPageFinished(view, url);
            if (url != null && (url.startsWith("http://") || url.startsWith("https://"))) {
                view.loadUrl(JavaScriptInterface.getAssetsJS(MainActivity.this, "rgbTextSelection.js"));
            }
        }

        private void initSnapdrop() {
            if (MainActivity.this.isFinishing()) {
                return; // too late to do anything at this point in time...
            }
            //website initialisation
            Log.w("WebView", "load init script...");
            binding.webview.evaluateJavascript(JavaScriptInterface.getAssetsJS(MainActivity.this, "init.js"),
                    returnValue -> {
                        syncWebViewLocale();
                        binding.loadAnimator.animate().alpha(0)
                                .withEndAction(() -> binding.webview.animate().alpha(1).start());
                    });
            binding.webview.evaluateJavascript(JavaScriptInterface.getSendTextDialogWithPreInsertedString(getTextFromUploadIntent()), null);

            final List<Uri> uris = new ArrayList<>();
            final Uri[] results = getUploadFromIntentUris(uploadIntent);
            if (results != null) {
                for (Uri uri : results) {
                    if (uri != null) {
                        uris.add(uri);
                    }
                }
            }
            if (!uris.isEmpty()) {
                try {
                    final ByteArrayOutputStream byteArrayOutputStream = new ByteArrayOutputStream();
                    final Base64OutputStream base64OutputStream = new Base64OutputStream(byteArrayOutputStream, Base64.DEFAULT);

                    // Create ZIP data and stream it directly into the Base64 encoder
                    ZipUtils.createZipFromUris(MainActivity.this, uris, base64OutputStream);
                    base64OutputStream.close();

                    final String base64String = byteArrayOutputStream.toString();
                    binding.webview.evaluateJavascript("pairDrop.base64Dialog.processBase64Zip('" + base64String.replace("\n", "") + "');", null);
                } catch (IOException e) {
                    // ignore
                }
            }



            WebsiteLocalizer.localizeIfNotBuiltIn(binding.webview);
            Log.w("WebView", "init end.");
        }

        @Override
        public void onPageStarted(final WebView view, final String url, final Bitmap favicon) {
            super.onPageStarted(view, url, favicon);

            final Handler handler = new Handler();
            final int delay = 500; // milliseconds
            state.setCurrentlyLoading(true);

            // discover network loss while currently loading
            handler.postDelayed(new Runnable() {
                public void run() {
                    //do something
                    if (state.isCurrentlyLoading()) {
                        if (NetworkUtils.isInternetAvailable()) {
                            handler.postDelayed(this, delay);
                        } else {
                            refreshWebsite();
                        }
                    }
                }
            }, delay);

            // progress returns 10% even if server is unavailable.
            // Discover timeouts way before net::ERR_CONNECTION_TIMED_OUT gets triggered.
            // Don't use WebView.getProgress() as it will return zero if load is finished.
            handler.postDelayed(() -> {
                if (state.getLoadProgress() <= 10) {
                    handleTimeout();
                }
            }, 5000);

        }

        @RequiresApi(api = Build.VERSION_CODES.M)
        @Override
        public void onReceivedError(final WebView view, final WebResourceRequest request, final WebResourceError error) {

            state.setCurrentlyLoading(false);

            Log.e("WebViewError", "Error on accessing " + request.getUrl() + ", " + error.getDescription() + " (ErrorCode " + error.getErrorCode() + ")");

            if (error.getErrorCode() == ERROR_CONNECT || error.getErrorCode() == ERROR_TIMEOUT) {
                Log.e("WebViewError", "Connection timed out!");
                showScreenNoConnection(false);
            } else {
                showScreenNoConnection(true);
            }
        }

        private void handleTimeout() {
            Log.e("WebViewError", "Connection timed out!");
            showScreenNoConnection(false);
        }
    }

    private void copyTempToDownloads(final JavaScriptInterface.FileHeader fileHeader) {
        if (Long.parseLong(fileHeader.getSize()) > 25 * 1024 * 1024) {
            Snackbar.make(binding.pullToRefresh, R.string.download_save_pending, Snackbar.LENGTH_INDEFINITE).show();
            resetUploadIntent(); // the snackbar will dismiss the "files are selected" message, therefore also reset the upload intent.
        }

        if (Build.VERSION.SDK_INT > 28) {
            fileDownloadedIntent(fileHeader.getFileUri(), fileHeader);
        } else {
            executor.execute(() -> {
                final FileDescription fileDescription = new FileDescription(fileHeader.getName(), "", fileHeader.getMime());
                final DocumentFile saveLocation = getSaveLocation();
                final DocumentFile source = DocumentFile.fromFile(new File(fileHeader.getFileUri().getPath()));
                if (saveLocation != null) {
                    DocumentFileUtils.moveFileTo(source, getApplicationContext(), saveLocation, fileDescription, fileCallback(fileHeader));
                } else {
                    onFailedMovingTempFile("Missing storage permissions");
                }
            });
        }
    }

    public static DocumentFile getSaveLocation() {
        final String downloadsFolder = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).getPath();
        final Context context = SnapdropApplication.getInstance();
        final SharedPreferences preferences = PreferenceManager.getDefaultSharedPreferences(context);
        final String path = preferences.getString(context.getString(R.string.pref_save_location), downloadsFolder);
        return DocumentFileCompat.fromFullPath(context, path, DocumentFileType.FOLDER, true);
    }

    public static boolean isCustomSaveLocation() {
        final Context context = SnapdropApplication.getInstance();
        final SharedPreferences preferences = PreferenceManager.getDefaultSharedPreferences(context);
        return preferences.getString(context.getString(R.string.pref_save_location), null) != null;
    }

    private void onFailedMovingTempFile(final String errorMessage) {
        Log.d("SimpleStorage", errorMessage);
        handler.post(() -> {
            Snackbar.make(binding.pullToRefresh, errorMessage, Snackbar.LENGTH_LONG).show();
            resetUploadIntent(); // the snackbar will dismiss the "files are selected" message, therefore also reset the upload intent.
        });
    }

    private FileCallback fileCallback(final JavaScriptInterface.FileHeader fileHeader) {
        return new FileCallback() {
            @Override
            public void onFailed(@NonNull final FileCallback.ErrorCode errorCode) {
                onFailedMovingTempFile(errorCode.toString());
            }

            @Override
            public void onCompleted(@NonNull final Object file) {
                final Uri uri;

                if (file instanceof MediaFile) {
                    final MediaFile mediaFile = (MediaFile) file;
                    uri = mediaFile.getUri();
                } else if (file instanceof DocumentFile) {
                    final DocumentFile documentFile = (DocumentFile) file;
                    final Context context = getApplicationContext();
                    uri = DocumentFileUtils.isRawFile(documentFile)
                            ? FileProvider.getUriForFile(context, getPackageName() + ".provider", DocumentFileUtils.toRawFile(documentFile, context))
                            : documentFile.getUri();
                } else {
                    return;
                }

                fileDownloadedIntent(uri, fileHeader);
            }
        };
    }

    private boolean consumePendingExternalShare(final Uri uri, final JavaScriptInterface.FileHeader fileHeader) {
        final PendingExternalShare request;
        synchronized (pendingExternalShareLock) {
            request = pendingExternalShare;
            if (request == null || !request.name.equals(fileHeader.getName())) return false;
            pendingExternalShare = null;
        }

        final String target = request.target;
        final String mime = request.mime;
        try {
            final Intent shareIntent;
            if ("instagram-story".equals(target)) {
                shareIntent = new Intent("com.instagram.share.ADD_TO_STORY");
                shareIntent.setPackage("com.instagram.android");
                shareIntent.setDataAndType(uri, mime);
                shareIntent.putExtra("source_application", getPackageName());
            } else {
                shareIntent = new Intent(Intent.ACTION_SEND);
                shareIntent.setPackage("com.instagram.android");
                shareIntent.setType(mime);
                shareIntent.putExtra(Intent.EXTRA_STREAM, uri);
            }
            shareIntent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            grantUriPermission("com.instagram.android", uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            if (getPackageManager().resolveActivity(shareIntent, PackageManager.MATCH_DEFAULT_ONLY) != null) {
                try {
                    startActivity(shareIntent);
                    return true;
                } catch (ActivityNotFoundException | SecurityException e) {
                    Log.w("DropAndroidShare", "Direct Instagram share failed; using chooser", e);
                }
            }

            final Intent fallback = new Intent(Intent.ACTION_SEND);
            fallback.setType(mime);
            fallback.putExtra(Intent.EXTRA_STREAM, uri);
            fallback.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            try {
                startActivity(Intent.createChooser(fallback, getString(R.string.share)));
                return true;
            } catch (ActivityNotFoundException | SecurityException e) {
                Log.w("DropAndroidShare", "Native share chooser unavailable", e);
            }
        } catch (ActivityNotFoundException | SecurityException e) {
            Log.w("DropAndroidShare", "Instagram share setup failed; using chooser", e);
            final Intent fallback = new Intent(Intent.ACTION_SEND);
            fallback.setType(mime);
            fallback.putExtra(Intent.EXTRA_STREAM, uri);
            fallback.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            try {
                startActivity(Intent.createChooser(fallback, getString(R.string.share)));
                return true;
            } catch (ActivityNotFoundException | SecurityException chooserError) {
                Log.w("DropAndroidShare", "Native share chooser unavailable", chooserError);
            }
        }
        return false;
    }

    private static final class PendingExternalShare {
        final String name;
        final String mime;
        final String target;

        PendingExternalShare(final String name, final String mime, final String target) {
            this.name = name;
            this.mime = mime;
            this.target = target;
        }
    }

    private void fileDownloadedIntent(final Uri uri, final JavaScriptInterface.FileHeader fileHeader) {
        if (consumePendingExternalShare(uri, fileHeader)) {
            resetUploadIntent();
            return;
        }

        final int notificationId = (int) SystemClock.uptimeMillis();
        final boolean isApk = fileHeader.getName().toLowerCase().endsWith(".apk");

        final Intent intent = new Intent();
        intent.setAction(isApk ? Intent.ACTION_INSTALL_PACKAGE : Intent.ACTION_VIEW);
        intent.setDataAndType(uri, isApk ? "application/vnd.android.package-archive" : fileHeader.getMime());
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);

        final PendingIntent pendingIntent = PendingIntent.getActivity(MainActivity.this, 1, intent, Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_CANCEL_CURRENT : PendingIntent.FLAG_CANCEL_CURRENT);
        final String channelId = "MYCHANNEL";
        final NotificationManager notificationManager = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        final Notification notification;

        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            final NotificationChannel notificationChannel = new NotificationChannel(channelId, getString(R.string.notification_channel_name), NotificationManager.IMPORTANCE_DEFAULT);
            notification = new Notification.Builder(MainActivity.this, channelId)
                    .setContentText(fileHeader.getName())
                    .setContentTitle(getString(R.string.download_successful))
                    .setContentIntent(pendingIntent)
                    .setChannelId(channelId)
                    .setSmallIcon(android.R.drawable.stat_sys_download_done)
                    .setAutoCancel(true)
                    .build();
            if (notificationManager != null) {
                notificationManager.createNotificationChannel(notificationChannel);
            }

        } else {
            notification = new NotificationCompat.Builder(MainActivity.this, channelId)
                    .setDefaults(NotificationCompat.DEFAULT_ALL)
                    .setWhen(System.currentTimeMillis())
                    .setSmallIcon(android.R.drawable.stat_sys_download_done)
                    .setContentIntent(pendingIntent)
                    .setAutoCancel(true)
                    .setContentTitle(getString(R.string.download_successful))
                    .setContentText(fileHeader.getName())
                    .build();
        }

        if (notificationManager != null) {
            if (prefs.getBoolean(getString(R.string.pref_notifications), true)) {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || ContextCompat.checkSelfPermission(MainActivity.this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) {
                    notificationManager.notify(notificationId, notification);
                } else {
                    permissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS);
                }
            }

            notificationManager.notify(notificationId, notification);
        }

        final Snackbar snackbar = Snackbar.make(binding.pullToRefresh, R.string.download_successful, Snackbar.LENGTH_LONG)
                .setAction(isApk ? R.string.install : R.string.open, button -> {
                    try {
                        startActivity(intent);
                        notificationManager.cancel(notificationId);
                    } catch (Exception e) {
                        Snackbar.make(binding.pullToRefresh, R.string.err_no_app, Snackbar.LENGTH_SHORT).show();
                    }

                });
        snackbar.show();

        // the snackbar will dismiss the "files are selected" message, therefore also reset the upload intent.
        resetUploadIntent();
    }

}
