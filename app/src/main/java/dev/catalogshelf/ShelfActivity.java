package dev.catalogshelf;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentValues;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.database.Cursor;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.text.InputType;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowInsets;
import android.widget.*;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.InputStream;
import java.io.OutputStream;
import okhttp3.Response;
import java.net.URLEncoder;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class ShelfActivity extends Activity {
    private static final int REQUEST_UPDATE_PERMISSION = 21;
    private static final int LIST_ROWS_MIN = 4;
    private static final int LIST_ROWS_MAX = 12;
    private static final int GRID_DIMENSION_MIN = 2;
    private static final int GRID_DIMENSION_MAX = 6;
    private static final String[] FORMATS = {"FB2","EPUB","MOBI","PDF","TXT","RTF","DOC","HTML","DJVU","MP3","CBZ","CBR","LRF"};
    private static final String[] MIMES = {"application/x-fictionbook+xml","application/epub+zip",
            "application/x-mobipocket-ebook","application/pdf","text/plain","application/rtf",
            "application/msword","text/html","image/vnd.djvu","audio/mpeg","application/x-cbz",
            "application/x-cbr","application/x-sony-bbeb"};
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final ExecutorService catalogWorker = Executors.newCachedThreadPool();
    private final ExecutorService libraryFileWorker = Executors.newSingleThreadExecutor();
    private final java.util.Set<Uri> pendingFileChanges = new java.util.HashSet<>();
    private boolean updateDownloading;
    private Runnable pendingUpdateInstall;
    private Opds.Request catalogRequest;
    private java.util.concurrent.Future<?> catalogTask;
    private Runnable resetCatalogLoading;
    private final ExecutorService scanner = Executors.newSingleThreadExecutor(task -> new Thread(() -> {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
        task.run();
    },"library-scanner"));
    // Let waiting page and folder reads run between books during a scan.
    private final java.util.concurrent.locks.ReentrantLock metadataLock =
            new java.util.concurrent.locks.ReentrantLock(true);
    private final ExecutorService metadataWorker = Executors.newSingleThreadExecutor();
    private static final int SORT_METADATA_THREADS = 8;
    private final ExecutorService sortMetadataWorker = Executors.newFixedThreadPool(SORT_METADATA_THREADS);
    private final java.util.Map<Uri,LibraryScan> libraryScans = new java.util.HashMap<>();
    private final java.util.Map<Uri,Integer> pendingLibraryFileChanges = new java.util.HashMap<>();
    private final List<JSONObject> sources = new ArrayList<>();
    private final Deque<Runnable> back = new ArrayDeque<>();
    private SharedPreferences data;
    private LinearLayout body, toolbar, gridRow;
    private View coverPreview;
    private android.widget.FrameLayout pageFrame;
    private int gridColumn, columns;
    private final ExecutorService artwork = Executors.newFixedThreadPool(2);
    private static final Object CATALOG_ICON_CACHE_LOCK = new Object();
    private final android.util.LruCache<String, android.graphics.Bitmap> covers = new android.util.LruCache<>(12 * 1024 * 1024) {
        @Override protected int sizeOf(String key, android.graphics.Bitmap bitmap) { return bitmap.getByteCount(); }
    };
    private LibraryMetadata metadata;
    private LibraryIndex libraryIndex;
    private final Object folderSnapshotsLock = new Object();
    private volatile long folderSnapshotsRevision;
    private final android.util.LruCache<List<String>,List<FileEntry>> folderSnapshots =
            new android.util.LruCache<>(20000) {
                @Override protected int sizeOf(List<String> key,List<FileEntry> entries) {
                    return entries.size();
                }
            };
    private SharedPreferences libraryIndexRevisions;
    private final Object downloadRecordsLock = new Object();
    private PopupWindow openMenu;
    private int menuRotation;
    private final android.hardware.display.DisplayManager.DisplayListener menuDisplayListener =
            new android.hardware.display.DisplayManager.DisplayListener() {
        @Override public void onDisplayAdded(int id) {}
        @Override public void onDisplayRemoved(int id) {}
        @Override public void onDisplayChanged(int id) {
            if (openMenu != null && menuRotation != getWindowManager().getDefaultDisplay().getRotation())
                openMenu.dismiss();
        }
    };
    private java.util.concurrent.Future<?> listing;
    private boolean grid;
    private ScrollView scroll;
    private LinearLayout footer;
    private java.util.function.IntConsumer flipPage;
    private FormPager formPager;
    private final int[] settingsFormPage = {0};
    private SharedPreferences folderCounts;
    private volatile int folderCountsRevision;
    private float pageTouchX, pageTouchY;
    private boolean pageGesture;
    private Runnable finishConfiguration;
    private Runnable layoutAbout;
    private final int[] homePage = {0};
    private final java.util.Map<String,Integer> activeDownloads = new java.util.HashMap<>();
    private final java.util.Set<String> failedDownloads = new java.util.HashSet<>();
    private ImageButton bookDownloadButton;
    private String bookDownloadKey;
    private Runnable volumeRefresh;
    private final android.content.BroadcastReceiver volumeReceiver = new android.content.BroadcastReceiver() {
        @Override public void onReceive(android.content.Context context,Intent intent) {
            if (volumeRefresh != null) volumeRefresh.run();
        }
    };
    private volatile int generation;
    private int ink, panel, accent;
    private static final int PRESSED_LINK_COLOR = 0xffaaaaaa;
    private static final int SETTINGS_ABOUT = 4;
    private static final int SETTINGS_ROW_INSET_DP = 10;
    private int settingsPage;
    private LinearLayout chrome;
    private Boolean settingsGridTab;
    private String layoutScope = "";
    private String pendingLibrary;
    private boolean returnToLibraryConfiguration;
    private int replacingLibrary = -1;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        okhttp3.OkHttp.INSTANCE.initialize(getApplicationContext());
        metadata = new LibraryMetadata(this);
        libraryIndex = LibraryIndex.get(this);
        libraryIndexRevisions = getSharedPreferences("library-index-revisions",MODE_PRIVATE);
        data = getSharedPreferences("shelf", MODE_PRIVATE);
        applyOrientation();
        folderCounts = getSharedPreferences("folder-counts", MODE_PRIVATE);
        try {
            JSONArray saved = new JSONArray(data.getString("sources", "[]"));
            for (int i = 0; i < saved.length(); i++) sources.add(saved.getJSONObject(i));
            migrateCatalogPasswords();
            boolean scoped = false;
            for (JSONObject source : sources) {
                if (!source.has("tree") && !source.has("cacheScope")) {
                    renewCatalogCacheScope(source);
                    scoped = true;
                }
            }
            if (scoped) save();
            if (data.contains("authorFolders") || data.contains("folderAuthorOrder")) {
                String mainTree = data.getString("mainLibrary","");
                for (JSONObject source : sources) {
                    if (!source.has("tree") || !mainTree.equals(source.optString("tree"))) continue;
                    if (!source.has("authorFolders")) source.put("authorFolders",data.getBoolean("authorFolders",true));
                    if (!source.has("folderAuthorOrder")) source.put("folderAuthorOrder",data.getInt("folderAuthorOrder",1));
                    break;
                }
                data.edit().putString("sources",new JSONArray(sources).toString())
                        .remove("authorFolders").remove("folderAuthorOrder").apply();
            }
        } catch (Exception e) { toastError(R.string.error_sources); }
        if (state != null) {
            pendingLibrary = state.getString("pendingLibrary");
            returnToLibraryConfiguration = state.getBoolean("returnToLibraryConfiguration");
            replacingLibrary = state.getInt("replacingLibrary",-1);
        }
        ensureMainLibrary();
        pruneLibraryPermissions();
        metadataWorker.execute(this::pruneCatalogIcons);
        for (String key : libraryIndexRevisions.getAll().keySet()) {
            if (key.startsWith("discard:")) queueLibraryDiscard(Uri.parse(key.substring("discard:".length())));
        }
        android.content.IntentFilter volumeEvents = new android.content.IntentFilter();
        volumeEvents.addAction(Intent.ACTION_MEDIA_MOUNTED);
        volumeEvents.addAction(Intent.ACTION_MEDIA_UNMOUNTED);
        volumeEvents.addAction(Intent.ACTION_MEDIA_REMOVED);
        volumeEvents.addAction(Intent.ACTION_MEDIA_BAD_REMOVAL);
        volumeEvents.addDataScheme("file");
        registerReceiver(volumeReceiver,volumeEvents);
        getSystemService(android.hardware.display.DisplayManager.class).registerDisplayListener(menuDisplayListener,null);
        home();
        if (state != null && state.containsKey("settingsSection")) {
            back.push(this::home);
            settingsPage = state.getInt("settingsSection");
            settingsFormPage[0] = state.getInt("settingsFormPage");
            settings();
        }
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        state.putString("pendingLibrary",pendingLibrary);
        state.putBoolean("returnToLibraryConfiguration",returnToLibraryConfiguration);
        state.putInt("replacingLibrary",replacingLibrary);
        if (settingsVisible) {
            state.putInt("settingsSection",settingsPage);
            state.putInt("settingsFormPage",settingsFormPage[0]);
        }
        super.onSaveInstanceState(state);
    }

    private void ensureMainLibrary() {
        String main = data.getString("mainLibrary","");
        String firstInternal = "";
        for (JSONObject source : sources) {
            String tree = source.optString("tree");
            if (tree.isEmpty()) continue;
            if (tree.equals(main)) return;
            if (firstInternal.isEmpty() && !onSdCard(Uri.parse(tree))) firstInternal = tree;
        }
        if (!firstInternal.equals(main)) {
            SharedPreferences.Editor settings = data.edit();
            if (firstInternal.isEmpty()) settings.remove("mainLibrary");
            else settings.putString("mainLibrary",firstInternal);
            settings.apply();
        }
    }

    private void save() {
        data.edit().putString("sources",new JSONArray(sources).toString()).apply();
        metadataWorker.execute(this::pruneCatalogIcons);
    }
    private int dp(float value) { return Math.round(value * getResources().getDisplayMetrics().density); }
    private String localizedString(int resource, Object... args) {
        android.content.res.Configuration config = new android.content.res.Configuration();
        config.setLocale(usesRussian() ? new Locale("ru") : Locale.ENGLISH);
        return createConfigurationContext(config).getString(resource,args);
    }

    private void toastError(int resource) {
        Toast.makeText(this,localizedString(resource),Toast.LENGTH_LONG).show();
    }

    private void toast(String message) { Toast.makeText(this, local(message), Toast.LENGTH_LONG).show(); }
    private LibraryScreen libraryScreen;
    private volatile int libraryRequest;
    private boolean fixedPages;
    private View footerDivider;
    private View settingsSectionDivider;
    private boolean settingsVisible;

    private boolean darkTheme() {
        int preference = data.getInt("theme",0);
        if (preference != 2) return preference == 1;
        return (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
    }

    private int inactiveColor() {
        return darkTheme() ? 0xff7f7f7f : 0xffaaaaaa;
    }

    private void applyOrientation() {
        int[] orientations = {ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED,
                ActivityInfo.SCREEN_ORIENTATION_PORTRAIT,ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE};
        int requested = orientations[clamp(data.getInt("orientation",0),0,orientations.length-1)];
        if (getRequestedOrientation() != requested) setRequestedOrientation(requested);
    }

    private void applySystemBars() {
        boolean fullScreen = data.getBoolean("fullScreen",false);
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            android.view.WindowInsetsController bars = getWindow().getInsetsController();
            if (bars == null) return;
            int light = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                    | android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
            bars.setSystemBarsAppearance(darkTheme() ? 0 : light,light);
            bars.setSystemBarsBehavior(android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            if (fullScreen) bars.hide(WindowInsets.Type.systemBars());
            else bars.show(WindowInsets.Type.systemBars());
        } else {
            int flags = darkTheme() ? 0 : View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            if (fullScreen) flags |= View.SYSTEM_UI_FLAG_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY;
            getWindow().getDecorView().setSystemUiVisibility(flags);
        }
    }

    private TextView loadingHeading;
    private Runnable loadingDots;

    private void stopLoadingDots() {
        if (loadingHeading == null) return;
        loadingHeading.removeCallbacks(loadingDots);
        loadingHeading = null;
        loadingDots = null;
    }

    private void animateLoadingHeading(TextView heading) {
        animateLoadingHeading(heading,"Loading");
    }

    private String loadingCaption(String title) {
        return "... " + local(title) + " ...";
    }

    private void animateLoadingHeading(TextView heading,String title) {
        if (loadingHeading == heading) return;
        stopLoadingDots();
        loadingHeading = heading;
        // Hide dots in fixed-width slots so the caption stays in place.
        String[] hiddenSlots = {"01", "0", "", "2", "12", "012"};
        String caption = loadingCaption(title);
        android.text.SpannableString[] frames = new android.text.SpannableString[hiddenSlots.length];
        for (int step = 0; step < frames.length; step++) {
            android.text.SpannableString frame = new android.text.SpannableString(caption);
            for (int i = 0; i < hiddenSlots[step].length(); i++) {
                int left = hiddenSlots[step].charAt(i)-'0';
                int right = caption.length()-1-left;
                frame.setSpan(new android.text.style.ForegroundColorSpan(Color.TRANSPARENT),
                        left,left+1,android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                frame.setSpan(new android.text.style.ForegroundColorSpan(Color.TRANSPARENT),
                        right,right+1,android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            frames[step] = frame;
        }
        loadingDots = new Runnable() {
            private int step;

            @Override public void run() {
                heading.setText(frames[step]);
                step = (step + 1) % frames.length;
                heading.postDelayed(this,350);
            }
        };
        loadingDots.run();
    }

    private void screen(String title) {
        screen(title,false);
    }

    private void screen(String title,boolean allowBackToHome) {
        screenWithDisplayTitle(local(title),allowBackToHome);
    }

    private void screenWithDisplayTitle(String title,boolean allowBackToHome) {
        if (openMenu != null) openMenu.dismiss();
        cancelCatalogLoad();
        stopLoadingDots();
        settingsVisible = false;
        settingsSectionDivider = null;
        closeCoverPreview();
        libraryScreen = null;
        generation++;
        volumeRefresh = null;
        bookDownloadButton = null;
        bookDownloadKey = null;
        flipPage = null;
        formPager = null;
        fixedPages = false;
        finishConfiguration = null;
        layoutAbout = null;
        grid = false;
        gridColumn = 0;
        columns = pageColumnCount("");
        layoutScope = "";
        gridRow = null;
        boolean dark = darkTheme();
        int gray = 17 * Math.max(0,Math.min(4,data.getInt("brightness",0)));
        panel = !dark ? Color.WHITE : Color.rgb(gray,gray,gray);
        ink = !dark ? Color.BLACK : Color.WHITE;
        accent = !dark ? Color.BLACK : Color.WHITE;
        LinearLayout root = new LinearLayout(this);
        chrome = root;
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(panel);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            view.setPadding(bars.left,bars.top,bars.right,bars.bottom);
            return insets;
        });
        if (android.os.Build.VERSION.SDK_INT < 30) root.setOnApplyWindowInsetsListener((view,insets) -> {
            view.setPadding(insets.getSystemWindowInsetLeft(),insets.getSystemWindowInsetTop(),
                    insets.getSystemWindowInsetRight(),insets.getSystemWindowInsetBottom());
            return insets;
        });

        getWindow().getDecorView().setBackgroundColor(panel);
        getWindow().setNavigationBarContrastEnforced(false);
        setContentView(root);
        applySystemBars();
        root.requestApplyInsets();
        toolbar = new LinearLayout(this);
        toolbar.setGravity(android.view.Gravity.CENTER_VERTICAL);
        strip(toolbar);
        TextView header = literalLabel(title,16);
        int toolbarHeight = Math.max(toolbarButtonWidth(),panelLineHeight(header));
        root.addView(toolbar,new LinearLayout.LayoutParams(-1,toolbarHeight));
        if (!back.isEmpty()) {
            ImageButton backButton = iconButton(R.drawable.button_back,"Back",this::onBackPressed);
            backButton.setTooltipText(null);
            if (allowBackToHome) backButton.setOnLongClickListener(view -> backToHome());
            addToolbarIcon(backButton);
        }
        else addToolbarIcon(iconButton(R.drawable.ic_home,"About",this::about));
        header.setSingleLine(true);
        header.setEllipsize(android.text.TextUtils.TruncateAt.END);
        header.setGravity(android.view.Gravity.START | android.view.Gravity.CENTER_VERTICAL);
        toolbar.addView(header,new LinearLayout.LayoutParams(0,-1,1));
        divider(root);
        scroll = new ScrollView(this) {
            @Override protected void onMeasure(int widthSpec,int heightSpec) {
                super.onMeasure(widthSpec,heightSpec);
                if (fixedPages && getChildCount() != 0) {
                    getChildAt(0).measure(
                            MeasureSpec.makeMeasureSpec(getMeasuredWidth(),MeasureSpec.EXACTLY),
                            MeasureSpec.makeMeasureSpec(getMeasuredHeight(),MeasureSpec.EXACTLY));
                }
            }

            @Override public boolean onInterceptTouchEvent(android.view.MotionEvent event) {
                return !fixedPages && formPager == null && super.onInterceptTouchEvent(event);
            }

            @Override public boolean onTouchEvent(android.view.MotionEvent event) {
                return !fixedPages && formPager == null && super.onTouchEvent(event);
            }
        };
        pageFrame = new android.widget.FrameLayout(this);
        pageFrame.addView(scroll,new android.widget.FrameLayout.LayoutParams(-1,-1));
        root.addView(pageFrame,new LinearLayout.LayoutParams(-1,0,1));
        body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(body);
        divider(root);
        footerDivider = root.getChildAt(root.getChildCount()-1);
        footer = new LinearLayout(this);
        footer.setGravity(android.view.Gravity.CENTER);
        strip(footer);
        root.addView(footer,new LinearLayout.LayoutParams(-1,systemTextControlHeight(35,21)));
    }

    private void strip(View view) {
        if (!darkTheme()) view.setBackgroundResource(R.drawable.header_gray);
        else view.setBackgroundColor(panel);
    }

    private void divider(LinearLayout parent) {
        divider(parent,parent.getChildCount());
    }

    private void divider(LinearLayout parent,int position) {
        View line = new View(this);
        line.setBackgroundColor(ink);
        parent.addView(line,position,new LinearLayout.LayoutParams(-1,dp(1)));
    }

    private int toolbarIconHeight() {
        return getResources().getDimensionPixelSize(R.dimen.toolbar_icon_height);
    }

    private int toolbarButtonWidth() {
        return Math.max(toolbarIconHeight(),systemTextControlHeight(0,21));
    }

    private void addToolbarIcon(ImageView icon) {
        addToolbarIcon(icon,toolbar.getChildCount());
    }

    private void addToolbarIcon(ImageView icon,int index) {
        int width = toolbarButtonWidth();
        int iconSize = Math.round(width*.75f);
        int padding = (width-iconSize)/2;
        fitPanelIcon(icon,toolbar.getLayoutParams().height,iconSize,padding);
        toolbar.addView(icon,index,new LinearLayout.LayoutParams(width,-1));
    }

    private void fitPanelIcon(ImageView icon,int height,int size,int horizontalPadding) {
        int inset = Math.max(0,height-size);
        int start = inset/2;
        int end = inset-start;
        icon.setPadding(horizontalPadding,start,horizontalPadding,end);
        icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
    }

    private int panelLineHeight(TextView text) {
        android.graphics.Paint.FontMetricsInt metrics = text.getPaint().getFontMetricsInt();
        return metrics.bottom-metrics.top;
    }

    private LinearLayout.LayoutParams iconSize() { return new LinearLayout.LayoutParams(dp(36),-1); }

    private ImageButton iconButton(int resource, String name, Runnable action) {
        ImageButton view = new ImageButton(this);
        view.setBackgroundColor(Color.TRANSPARENT);
        view.setForeground(pressedOutline());
        view.setPadding(dp(7),dp(6),dp(7),dp(6));
        view.setScaleType(ImageView.ScaleType.FIT_CENTER);
        view.setImageResource(resource);
        if (darkTheme()) view.setColorFilter(ink);
        view.setContentDescription(local(name));
        view.setOnClickListener(v -> action.run());
        return view;
    }

    private int textSizePercent() {
        return clamp(data.getInt("textSizePercent",100),50,200);
    }

    private float textPixels(float size) {
        return android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP,
                size*textSizePercent()/100f,getResources().getDisplayMetrics());
    }

    private void setScaledTextSize(TextView view,float size) {
        view.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX,textPixels(size));
    }

    private int textControlHeight(float originalDp,float textSp) {
        return Math.max(dp(originalDp),Math.round(textPixels(textSp))+dp(8));
    }

    private int systemTextControlHeight(float originalDp,float textSp) {
        float size = android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP,
                textSp,getResources().getDisplayMetrics());
        return Math.max(dp(originalDp),Math.round(size)+dp(8));
    }

    private android.content.Context nativeTextContext() {
        if (textSizePercent() == 100) return this;
        android.content.res.Configuration config = new android.content.res.Configuration();
        config.fontScale = getResources().getConfiguration().fontScale*textSizePercent()/100f;
        android.view.ContextThemeWrapper context = new android.view.ContextThemeWrapper(this,getTheme());
        context.applyOverrideConfiguration(config);
        return context;
    }

    private TextView label(String name, int size) {
        return literalLabel(local(name),size);
    }

    private TextView literalLabel(String name,int size) {
        TextView view = new TextView(this);
        view.setText(name);
        setScaledTextSize(view,size);
        view.setTextColor(ink);
        return view;
    }

    private Button button(String name, Runnable action) {
        Button view = new Button(nativeTextContext());
        view.setText(local(name));
        view.setAllCaps(false);
        view.setTextColor(accent);
        view.setBackground(buttonFrame(ink));
        view.setOnClickListener(v -> action.run());
        return view;
    }

    private void action(String name, Runnable action) {
        int drawable;
        switch (name) {
            case "Add catalog": drawable = R.drawable.button_add; break;
            case "Options": drawable = R.drawable.button_more; break;
            case "Settings": drawable = R.drawable.ic_title_bar_preferences; break;
            case "Search": drawable = R.drawable.button_search; break;
            case "Refresh": case "Stop": drawable = R.drawable.ic_title_bar_rescan; break;
            case "Next": drawable = R.drawable.page_next; break;
            default:
                Button control = button(name,action);
                control.setMinWidth(0);
                control.setMinimumWidth(0);
                control.setPadding(dp(4),0,dp(4),0);
                setScaledTextSize(control,12);
                control.setBackgroundColor(Color.TRANSPARENT);
                control.setForeground(pressedOutline());
                control.setSingleLine(true);
                control.setEllipsize(android.text.TextUtils.TruncateAt.END);
                toolbar.addView(control,new LinearLayout.LayoutParams(toolbarButtonWidth(),-1));
                return;
        }
        addToolbarIcon(iconButton(drawable,name,action));
    }

    private LinearLayout row(String name, String detail, Runnable tap, Runnable hold) {
        LinearLayout row = createRow(name,detail,tap,hold);
        body.addView(row,new LinearLayout.LayoutParams(-1,-2));
        divider(body);
        return row;
    }

    private LinearLayout createRow(String name,String detail,Runnable tap,Runnable hold) {
        return createRow(new LinearLayout(this),local(name),detail.isEmpty() ? detail : local(detail),tap,hold);
    }

    private LinearLayout createRow(LinearLayout row,String name,String detail,Runnable tap,Runnable hold) {
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(dp(10),dp(10),dp(10),dp(10));
        row.addView(literalLabel(name,16));
        if (!detail.isEmpty()) row.addView(literalLabel(detail,12));
        row.setFocusable(tap != null);
        if (tap != null) {
            if (hold == null) row.setForeground(pressedOutline());
            row.setOnClickListener(v -> tap.run());
        }
        if (hold != null) row.setOnLongClickListener(v -> { hold.run(); return true; });
        return row;
    }

    private void home() {
        if (listing != null) listing.cancel(true);
        for (LibraryScan scan : libraryScans.values()) scan.cancel();
        libraryScans.clear();
        back.clear();
        screen(localizedString(R.string.app_name));
        volumeRefresh = this::home;
        useLayout("");
        action("Add catalog", () -> edit(null));
        action("Settings", () -> { back.push(this::home); openSettings(0); });
        renderSources("");
    }

    private void about() {
        back.push(this::home);
        showAbout();
    }

    private void showAbout() {
        screen("About");
        ImageView icon = new ImageView(this);
        icon.setImageResource(R.drawable.ic_about);
        icon.setPadding(dp(7),dp(6),dp(7),dp(6));
        if (darkTheme()) icon.setColorFilter(ink);
        addToolbarIcon(icon,1);
        action("Settings",() -> {
            back.push(this::showAbout);
            openSettings(3);
        });
        renderAbout();
    }

    private void renderAbout() {
        scroll.setFillViewport(true);
        body.setGravity(android.view.Gravity.CENTER);
        LinearLayout content = body;
        String appName = localizedString(R.string.app_name);
        TextView title = literalLabel(appName,16);
        title.setGravity(android.view.Gravity.CENTER);
        content.addView(title);
        TextView description = label("E-Ink optimized library and OPDS client",12);
        description.setGravity(android.view.Gravity.CENTER);
        description.setTypeface(android.graphics.Typeface.DEFAULT,android.graphics.Typeface.BOLD);
        content.addView(description);
        TextView version = label("",14);
        version.setGravity(android.view.Gravity.CENTER);
        try {
            android.content.pm.PackageInfo info = getPackageManager().getPackageInfo(getPackageName(),0);
            version.setText(android.text.Html.fromHtml(local("Version")+": <b>"
                    +info.versionName+"-"+info.getLongVersionCode()+"</b>",0));
        } catch (android.content.pm.PackageManager.NameNotFoundException impossible) {
            throw new IllegalStateException(impossible);
        }
        content.addView(version);
        int updateHeight = textControlHeight(34,14);
        TextView updateStatus = label("",14);
        String[] updateMessages = {
            loadingCaption("Checking for updates"), local("GitHub repository is not configured"),
            local("Could not check for updates"), local("You have the latest version"),
            loadingCaption("Downloading update"), local("Could not download update. Retry"),
            local("Could not open installer. Retry"), local("Allow installation and continue"),
            local("Download and install") + " 4.0.0-0000"
        };
        android.widget.FrameLayout updateRow = new android.widget.FrameLayout(this) {
            @Override protected void onMeasure(int widthSpec,int heightSpec) {
                int reservedHeight = updateHeight;
                int width = View.MeasureSpec.getSize(widthSpec);
                if (width > 0 && getResources().getConfiguration().orientation == Configuration.ORIENTATION_PORTRAIT) {
                    for (String message : updateMessages) {
                        android.text.StaticLayout layout = android.text.StaticLayout.Builder.obtain(
                                message,0,message.length(),updateStatus.getPaint(),width).build();
                        reservedHeight = Math.max(reservedHeight,layout.getHeight());
                    }
                }
                if (getMinimumHeight() != reservedHeight) setMinimumHeight(reservedHeight);
                super.onMeasure(widthSpec,heightSpec);
            }
        };
        updateStatus.setGravity(android.view.Gravity.CENTER);
        updateStatus.setMinimumHeight(updateHeight);
        updateStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        updateStatus.setVisibility(View.GONE);
        updateRow.addView(updateStatus,new android.widget.FrameLayout.LayoutParams(
                -1,-2,android.view.Gravity.CENTER));
        Button updates = new Button(nativeTextContext());
        updates.setText(local("Check for updates"));
        styleMenuItem(updates,version);
        updates.setBackground(buttonFrame(ink,false));
        updates.setPadding(dp(10),0,dp(10),0);
        updates.setGravity(android.view.Gravity.CENTER);
        updates.setAllCaps(false);
        updates.setTextColor(ink);
        updates.setMinWidth(0);
        updates.setMinimumWidth(0);
        updates.setMinHeight(0);
        updates.setMinimumHeight(updateHeight);
        updates.setOnClickListener(v -> checkForUpdates(updates,updateStatus));
        updateRow.addView(updates,new android.widget.FrameLayout.LayoutParams(
                -2,-2,android.view.Gravity.CENTER));
        LinearLayout.LayoutParams updateSize = new LinearLayout.LayoutParams(-1,-2);
        content.addView(updateRow,updateSize);
        ImageView artwork = new ImageView(this);
        artwork.setImageResource(R.drawable.book_stack_artwork);
        artwork.setContentDescription(appName);
        artwork.setOnClickListener(view -> {
            android.view.animation.Animation current = view.getAnimation();
            if (current != null && !current.hasEnded()) return;
            int self = android.view.animation.Animation.RELATIVE_TO_SELF;
            android.view.animation.RotateAnimation spin = new android.view.animation.RotateAnimation(
                    0f,1080f,self,.5f,self,.5f);
            spin.setDuration(1500);
            view.startAnimation(spin);
        });
        artwork.setScaleType(ImageView.ScaleType.FIT_CENTER);
        tintArtwork(artwork,R.drawable.book_stack_artwork);
        LinearLayout.LayoutParams artworkSize = new LinearLayout.LayoutParams(dp(62),dp(62));
        content.addView(artwork,0,artworkSize);
        layoutAbout = () -> {
            boolean portrait = getResources().getConfiguration().orientation == Configuration.ORIENTATION_PORTRAIT;
            int gapDivisor = portrait ? 1 : 2;
            content.setPadding(dp(16),dp(16 / gapDivisor),dp(16),dp(16 / gapDivisor));
            description.setPadding(dp(20),dp(12 / gapDivisor),dp(20),dp(8 / gapDivisor));
            artworkSize.bottomMargin = dp(6 / gapDivisor);
            artwork.setLayoutParams(artworkSize);
            updateSize.topMargin = dp(16 / gapDivisor);
            updateRow.setLayoutParams(updateSize);
            updateStatus.setSingleLine(!portrait);
            updateStatus.setEllipsize(portrait ? null : android.text.TextUtils.TruncateAt.END);
            updates.setSingleLine(!portrait);
            updates.setEllipsize(portrait ? null : android.text.TextUtils.TruncateAt.END);
        };
        layoutAbout.run();
        fixedPages = true;
        formPager = new FormPager(new int[]{0},true);
    }

    private void checkForUpdates(Button button,TextView status) {
        button.setVisibility(View.INVISIBLE);
        status.setVisibility(View.VISIBLE);
        String repository = getString(R.string.update_repository).trim();
        if (repository.isEmpty()) {
            status.setText(local("GitHub repository is not configured"));
            return;
        }
        int screenGeneration = generation;
        animateLoadingHeading(status,"Checking for updates");
        catalogWorker.execute(() -> {
            GitHubUpdates update;
            try {
                long installedVersion = getPackageManager().getPackageInfo(getPackageName(),0).getLongVersionCode();
                update = GitHubUpdates.check(repository,installedVersion);
            } catch (Exception failed) {
                runOnUiThread(() -> showUpdateResult(status,screenGeneration,null,true));
                return;
            }
            runOnUiThread(() -> showUpdateResult(status,screenGeneration,update,false));
        });
    }

    private void showUpdateResult(TextView status,int screenGeneration,GitHubUpdates update,boolean failed) {
        if (generation != screenGeneration || isFinishing() || isDestroyed()) return;
        stopLoadingDots();
        if (failed || update == null) {
            status.setText(local(failed ? "Could not check for updates" : "You have the latest version"));
            return;
        }
        updateStatus(status,local("Download and install") + " " + update.version,
                () -> downloadUpdate(status,screenGeneration,update));
    }

    private void updateStatus(TextView status,String message,Runnable action) {
        status.setText(message);
        int flags = status.getPaintFlags() & ~android.graphics.Paint.UNDERLINE_TEXT_FLAG;
        if (action != null) flags |= android.graphics.Paint.UNDERLINE_TEXT_FLAG;
        status.setPaintFlags(flags);
        status.setOnClickListener(action == null ? null : v -> action.run());
        status.setClickable(action != null);
        status.setFocusable(action != null);
    }

    private void downloadUpdate(TextView status,int screenGeneration,GitHubUpdates update) {
        if (updateDownloading) return;
        updateDownloading = true;
        updateStatus(status,local("Downloading update"),null);
        animateLoadingHeading(status,"Downloading update");
        catalogWorker.execute(() -> {
            boolean downloaded;
            try {
                update.download(getApplicationContext());
                downloaded = true;
            } catch (Exception failed) {
                downloaded = false;
            }
            boolean ready = downloaded;
            runOnUiThread(() -> {
                updateDownloading = false;
                if (generation != screenGeneration || isFinishing() || isDestroyed()) return;
                stopLoadingDots();
                if (ready) installUpdate(status,screenGeneration);
                else updateStatus(status,local("Could not download update. Retry"),
                        () -> downloadUpdate(status,screenGeneration,update));
            });
        });
    }

    private void installUpdate(TextView status,int screenGeneration) {
        if (generation != screenGeneration || isFinishing() || isDestroyed()) return;
        Runnable retry = () -> installUpdate(status,screenGeneration);
        try {
            if (!getPackageManager().canRequestPackageInstalls()) {
                updateStatus(status,local("Allow installation and continue"),retry);
                pendingUpdateInstall = retry;
                startActivityForResult(new Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.fromParts("package",getPackageName(),null)),REQUEST_UPDATE_PERMISSION);
                return;
            }
            Uri apk = UpdateApkProvider.uri(this);
            Intent installer = new Intent(Intent.ACTION_VIEW)
                    .setDataAndType(apk,UpdateApkProvider.MIME)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            updateStatus(status,local("Install update"),retry);
            startActivity(installer);
        } catch (android.content.ActivityNotFoundException | SecurityException unavailable) {
            pendingUpdateInstall = null;
            updateStatus(status,local("Could not open installer. Retry"),retry);
        }
    }

    private void section(String id, String title) {
        screenWithDisplayTitle(title,false);
        useLayout("");
        action("Add catalog", () -> edit(null,id));
        renderSources(id);
    }

    private void renderSources(String section) {
        List<JSONObject> sorted = new ArrayList<>(sources);
        sorted.removeIf(source -> !section.equals(source.optString("section")));
        if (section.isEmpty()) {
            List<android.os.storage.StorageVolume> volumes = getSystemService(android.os.storage.StorageManager.class)
                    .getStorageVolumes();
            sorted.removeIf(source -> source.has("tree") &&
                    !isLibraryMounted(Uri.parse(source.optString("tree")),volumes));
            for (android.os.storage.StorageVolume volume : volumes) {
                String card = volume.getUuid();
                if (!volume.isRemovable() || card == null || !isMounted(volume)) continue;
                if (sorted.stream().anyMatch(source -> card.equalsIgnoreCase(sdCardId(Uri.parse(source.optString("tree"))))))
                    continue;
                JSONObject entry = new JSONObject();
                try {
                    entry.put("card",card);
                } catch (org.json.JSONException impossible) { throw new IllegalStateException(impossible); }
                sorted.add(entry);
            }
        }
        sorted.sort(Comparator.<JSONObject,Boolean>comparing(s -> !s.has("tree") && !s.has("card"))
                .thenComparing(s -> s.optString("name"),String.CASE_INSENSITIVE_ORDER));
        if (section.isEmpty() && sorted.stream().noneMatch(source ->
                source.has("tree") && !onSdCard(Uri.parse(source.optString("tree"))))) {
            sorted.add(0,new JSONObject());
        }
        if (section.isEmpty()) {
            String mainTree = data.getString("mainLibrary","");
            sorted.sort(Comparator.comparing(source ->
                    !source.has("tree") || !mainTree.equals(source.optString("tree"))));
        }
        int[] page = section.isEmpty() ? homePage : new int[]{0};
        usePages(sorted.size(),page,(start,end) -> {
            for (JSONObject source : sorted.subList(start,end)) renderSource(section,source);
        });
    }

    private void renderSource(String section,JSONObject source) {
        boolean placeholder = source.length() == 0;
        boolean discoveredCard = source.has("card");
        boolean library = placeholder || discoveredCard || source.has("tree");
        String title = library ? source.optString("name",local("Library")) : source.optString("name");
        String card = source.optString("card",sdCardId(Uri.parse(source.optString("tree"))));
        boolean sd = !card.isEmpty();
        String detail = library ? source.optString("description",defaultLibraryDescription(card))
                : source.has("group") ? local("Catalog section") : source.optString("url");
        Runnable openSource = () -> {
            if (placeholder || discoveredCard) {
                pickLibraryFolder(source);
                return;
            }
            back.push(section.isEmpty() ? this::home : () -> reopenSection(section));
            if (source.has("group")) section(source.optString("group"),title);
            else if (source.has("tree")) {
                Uri tree = Uri.parse(source.optString("tree"));
                library(tree, DocumentsContract.getTreeDocumentId(tree), title, "");
            } else feed(source, source.optString("url"));
        };
        boolean needsFolder = placeholder || discoveredCard;
        Runnable options = needsFolder ? () -> editLibrary(source) : () -> configureSource(source);
        LinearLayout layout = grid ? new LinearLayout(this) : new LinearLayout(this) {
            @Override protected void onMeasure(int widthSpec,int heightSpec) {
                resizeListArtwork((LinearLayout.LayoutParams)getChildAt(0).getLayoutParams(),heightSpec);
                super.onMeasure(widthSpec,heightSpec);
            }
        };
        LinearLayout item = createRow(layout,title,detail,
                openSource,needsFolder ? null : options);
        if (needsFolder) item.setForeground(null);
        int artwork = library ? (sd ? R.drawable.memory_card_md : R.drawable.ic_reader_md)
                : R.drawable.blank_catalog_md;
        android.widget.FrameLayout pageItem = new android.widget.FrameLayout(this);
        pageItem.addView(item,new android.widget.FrameLayout.LayoutParams(-1,-1));
        String mainTree = data.getString("mainLibrary","");
        boolean main = placeholder ? mainTree.isEmpty() : source.has("tree") && source.optString("tree").equals(mainTree);
        decorateSource(pageItem,item,source,artwork,main,options);
        placePagedItem(pageItem);
    }

    private String defaultLibraryDescription(String card) {
        if (card.isEmpty()) return local("Internal storage");
        for (android.os.storage.StorageVolume volume :
                getSystemService(android.os.storage.StorageManager.class).getStorageVolumes()) {
            if (card.equalsIgnoreCase(volume.getUuid())) {
                String description = volume.getDescription(this);
                if (description != null && !description.trim().isEmpty()) return description;
            }
        }
        return local("SD card");
    }

    private boolean onSdCard(Uri tree) {
        return !sdCardId(tree).isEmpty();
    }

    private String sdCardId(Uri tree) {
        if (!"com.android.externalstorage.documents".equals(tree.getAuthority()) || !DocumentsContract.isTreeUri(tree))
            return "";
        String root = DocumentsContract.getTreeDocumentId(tree);
        int separator = root.indexOf(':');
        return separator < 0 || root.startsWith("primary:") ? "" : root.substring(0,separator);
    }

    private boolean isMounted(android.os.storage.StorageVolume volume) {
        String state = volume.getState();
        return android.os.Environment.MEDIA_MOUNTED.equals(state)
                || android.os.Environment.MEDIA_MOUNTED_READ_ONLY.equals(state);
    }

    private boolean isLibraryMounted(Uri tree,List<android.os.storage.StorageVolume> volumes) {
        String card = sdCardId(tree);
        return card.isEmpty() || volumes.stream().anyMatch(volume ->
                card.equalsIgnoreCase(volume.getUuid()) && isMounted(volume));
    }

    private void reopenSection(String id) {
        for (JSONObject source : sources) {
            if (id.equals(source.optString("group"))) {
                if (back.isEmpty()) back.push(this::home);
                section(id,source.optString("name"));
                return;
            }
        }
        home();
    }

    private void decorateSource(android.widget.FrameLayout card,LinearLayout item,JSONObject source,int artwork,boolean main,Runnable options) {
        ImageView icon = grid ? new HomeGridArtwork() : new PlaceholderArtwork(0.70f);
        icon.setImageResource(artwork);
        tintArtwork(icon,artwork);
        if (source.has("url")) renderCatalogIcon(icon,source,source.optBoolean("defaultIcon"));
        icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        if (grid) {
            configureHomeGridCard(card,item,main,icon,options);
            return;
        }
        LinearLayout text = new LinearLayout(this);
        text.setOrientation(LinearLayout.VERTICAL);
        while (item.getChildCount() != 0) {
            TextView field = (TextView)item.getChildAt(0);
            item.removeViewAt(0);
            field.setSingleLine(true);
            field.setEllipsize(android.text.TextUtils.TruncateAt.END);
            text.addView(field);
        }
        item.setOrientation(LinearLayout.HORIZONTAL);
        item.setGravity(android.view.Gravity.CENTER_VERTICAL);
        item.setPadding(0,0,0,0);
        item.addView(icon,new LinearLayout.LayoutParams(0,-1));
        item.addView(text,new LinearLayout.LayoutParams(0,-2,1));
        if (main) {
            ImageView star = new ImageView(this);
            star.setImageResource(R.drawable.ic_star);
            star.setPadding(dp(5),dp(5),dp(5),dp(5));
            if (darkTheme()) star.setColorFilter(ink);
            item.addView(star,new LinearLayout.LayoutParams(dp(20),dp(20)));
        }
        item.addView(sourceOptions(options),
                new LinearLayout.LayoutParams(dp(36),dp(36)));
    }

    private ImageButton sourceOptions(Runnable options) {
        return iconButton(R.drawable.button_more,"Options",options);
    }

    private void configureHomeGridCard(android.widget.FrameLayout card,LinearLayout item,boolean main,ImageView icon,Runnable options) {
        item.setPadding(dp(1),dp(1),dp(1),dp(1));
        LinearLayout caption = new LinearLayout(this);
        caption.setOrientation(LinearLayout.VERTICAL);
        caption.setPadding(dp(5),dp(5),dp(5),dp(5));
        while (item.getChildCount() > 0) {
            TextView line = (TextView)item.getChildAt(0);
            item.removeViewAt(0);
            setScaledTextSize(line,caption.getChildCount() == 0 ? 14 : 11);
            line.setGravity(android.view.Gravity.CENTER);
            line.setSingleLine(true);
            line.setEllipsize(android.text.TextUtils.TruncateAt.END);
            caption.addView(line,new LinearLayout.LayoutParams(-1,-2));
        }
        if (caption.getChildCount() == 1) {
            View title = caption.getChildAt(0);
            TextView subtitleSpace = label("",11);
            subtitleSpace.setSingleLine(true);
            subtitleSpace.setVisibility(View.INVISIBLE);
            caption.addView(subtitleSpace,new LinearLayout.LayoutParams(-1,-2));
            subtitleSpace.addOnLayoutChangeListener((view,left,top,right,bottom,oldLeft,oldTop,oldRight,oldBottom) ->
                    title.setTranslationY(view.getHeight()/2f));
        }
        item.addView(icon,new LinearLayout.LayoutParams(-1,0,1));
        View separator = new View(this);
        separator.setBackgroundColor(ink == Color.BLACK ? 0xff888888 : 0xffaaaaaa);
        item.addView(separator,new LinearLayout.LayoutParams(-1,dp(1)));
        item.addView(caption,new LinearLayout.LayoutParams(-1,-2));
        android.widget.FrameLayout.LayoutParams optionsPosition = new android.widget.FrameLayout.LayoutParams(
                dp(32),dp(32),android.view.Gravity.TOP | android.view.Gravity.END);
        optionsPosition.setMargins(dp(1),dp(1),dp(1),0);
        card.addView(sourceOptions(options),optionsPosition);
        if (main) {
            ImageView star = new ImageView(this);
            star.setImageResource(R.drawable.ic_star);
            star.setPadding(dp(5),dp(5),dp(5),dp(5));
            if (ink == Color.WHITE) star.setColorFilter(ink);
            android.widget.FrameLayout.LayoutParams corner = new android.widget.FrameLayout.LayoutParams(
                    dp(20),dp(20),android.view.Gravity.TOP | android.view.Gravity.START);
            card.addView(star,corner);
        }
    }

    private final class HomeGridArtwork extends ImageView {
        HomeGridArtwork() { super(ShelfActivity.this); }

        @Override protected void onDraw(android.graphics.Canvas canvas) {
            android.graphics.drawable.Drawable art = getDrawable();
            if (art == null || art.getIntrinsicWidth() <= 0 || art.getIntrinsicHeight() <= 0
                    || getWidth() == 0 || getHeight() == 0) {
                super.onDraw(canvas);
                return;
            }
            float w = art.getIntrinsicWidth();
            float h = art.getIntrinsicHeight();
            float allowance = Math.min(w,h)*0.5f;
            float fit = Math.min(getWidth()/w,getHeight()/h);
            float scale = Math.min(getWidth()/(w+allowance),getHeight()/(h+allowance))/fit;
            int state = canvas.save();
            canvas.scale(scale,scale,getWidth()/2f,getHeight()/2f);
            super.onDraw(canvas);
            canvas.restoreToCount(state);
        }
    }

    private void edit(JSONObject existing) {
        edit(existing,existing == null ? "" : existing.optString("section"));
    }

    private void edit(JSONObject existing, String section) {
        JSONObject source = existing == null ? new JSONObject() : existing;
        Runnable close = section.isEmpty() ? this::home : () -> reopenSection(section);
        back.push(close);
        TextView caption = configScreen(existing == null ? "Add catalog" : "Configuration","OPDS catalog",
                existing == null ? R.drawable.button_add : R.drawable.button_edit);
        if (existing != null) addToolbarIcon(iconButton(R.drawable.button_delete,"Delete catalog",
                () -> confirmRemove(source)));
        LinearLayout form = body;
        EditText name = existing == null ? null : configurationInput("",source.optString("name"),1);
        boolean[] useDefault = {source.optBoolean("defaultIcon")};
        if (name != null) {
            LinearLayout nameRow = nameFieldRow(form);
            nameRow.addView(name,new LinearLayout.LayoutParams(0,settingsChoiceHeight(),1));
            ImageButton icon = iconButton(R.drawable.blank_catalog_md,"Catalog icon",() -> {});
            icon.setForeground(null);
            icon.setPadding(0,0,0,0);
            icon.setDefaultFocusHighlightEnabled(false);
            renderCatalogIcon(icon,source,useDefault[0]);
            if (source.optString("feedIcon").isEmpty()) icon.setClickable(false);
            else icon.setOnClickListener(v -> {
                useDefault[0] = !useDefault[0];
                renderCatalogIcon(icon,source,useDefault[0]);
            });
            addConfigurationIcon(nameRow,icon);
        }
        EditText url = inlineConfigField(form,"Link",source.optString("url"),17);
        if (existing == null) url.setHint("https://server/opds");
        LinearLayout credentials = new LinearLayout(this);
        credentials.setGravity(android.view.Gravity.CENTER_VERTICAL);
        String oldUser = catalogUser(source);
        String decrypted;
        try { decrypted = catalogPassword(source); }
        catch (Opds.RequestException unavailable) { decrypted = null; }
        String oldPassword = decrypted;
        EditText user = configurationInput("Username",oldUser,1);
        EditText password = configurationInput("Password",oldPassword == null ? "" : oldPassword,
                android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        password.setTransformationMethod(android.text.method.PasswordTransformationMethod.getInstance());
        password.setSaveEnabled(false);
        if (oldPassword == null) password.setError(localizedString(R.string.error_catalog_secret));
        LinearLayout.LayoutParams userSpace = new LinearLayout.LayoutParams(0,settingsChoiceHeight(),1);
        userSpace.rightMargin = dp(6);
        credentials.addView(user,userSpace);
        credentials.addView(password,new LinearLayout.LayoutParams(0,settingsChoiceHeight(),1));
        addOrientationDependentField(form,"Authorization",credentials);
        if (name == null) configureFieldNavigation(true,url,user,password);
        else configureFieldNavigation(false,name,url,user,password);
        String[] order = {"Not specified","Surname first","Surname last"};
        int[] authorOrder = {source.optInt("authorOrder",data.getInt("catalogAuthorOrder",0))};
        Button author = menuChoiceField(order[authorOrder[0]],() -> {});
        author.setOnClickListener(v -> showChoices(author,order,index -> {
            authorOrder[0] = index;
            author.setText(local(order[index]));
        }));
        addChoiceRow(form,"Author name order in the catalog",author,false);
        TextView linkNotice = literalLabel("",12);
        linkNotice.setTypeface(linkNotice.getTypeface(),android.graphics.Typeface.ITALIC);
        linkNotice.setPadding(0,dp(4),0,dp(6));
        linkNotice.setVisibility(View.GONE);
        Runnable updateLinkNotice = () -> {
            String address = url.getText().toString().trim();
            boolean http = address.regionMatches(true,0,"http://",0,7);
            int message = http && user.length() > 0 ? R.string.warning_catalog_http_auth : 0;
            int visibility = message == 0 ? View.GONE : View.VISIBLE;
            String detail = message == 0 ? "" : localizedString(message);
            if (linkNotice.getVisibility() == visibility && detail.contentEquals(linkNotice.getText())) return;
            linkNotice.setText(detail);
            linkNotice.setVisibility(visibility);
            formPager.reflow();
        };
        finishConfiguration = () -> {
            if (catalogRequest != null) return;
            String enteredAddress = url.getText().toString();
            if (existing == null && enteredAddress.trim().isEmpty()) {
                hideKeyboard();
                back.pop().run();
                return;
            }
            try {
                boolean hasScheme = enteredAddress.trim().matches("(?s)[A-Za-z][A-Za-z0-9+.-]*://.*");
                String address = hasScheme ? enteredAddress : "https://" + enteredAddress;
                java.net.URI target = catalogHttpAddress(address);
                String origin = target == null ? "" : Opds.originKey(target);
                String username = user.getText().toString();
                String secret = password.getText().toString();
                if (oldPassword == null && !username.isEmpty() && secret.isEmpty()) {
                    revealFormField(password);
                    password.setError(localizedString(R.string.error_catalog_secret));
                    password.requestFocus();
                    return;
                }
                String encrypted;
                try {
                    encrypted = CatalogSecrets.encrypt(username.isEmpty() ? "" : secret,
                            target == null ? address : origin);
                } catch (Exception unavailable) {
                    toastError(R.string.error_catalog_secret);
                    return;
                }
                JSONObject updated = new JSONObject(source.toString());
                String title = name == null ? "" : name.getText().toString().trim();
                updated.put("name",title.isEmpty() ? (target == null ? address : target.getHost()) : title);
                if (!address.equals(source.optString("url"))
                        || !username.equals(oldUser)
                        || !secret.equals(oldPassword)
                        || (secret.isEmpty() && !source.optString("encryptedPassword").isEmpty())
                        || !source.has("cacheScope")) renewCatalogCacheScope(updated);
                updated.put("url",address);
                if (!origin.equals(source.optString("localOrigin")))
                    updated.remove("localOrigin");
                updated.put("authorization",!username.isEmpty());
                updated.put("user",username);
                updated.remove("password");
                if (encrypted.isEmpty()) updated.remove("encryptedPassword");
                else updated.put("encryptedPassword",encrypted);
                updated.put("section",section);
                updated.put("defaultIcon",useDefault[0]);
                updated.put("authorOrder",authorOrder[0]);
                hideKeyboard();
                if (existing == null && target != null) {
                    url.setEnabled(false);
                    user.setEnabled(false);
                    password.setEnabled(false);
                    author.setEnabled(false);
                    animateLoadingHeading(caption);
                    loadCatalog(this::stopLoadingDots,request -> {
                        Opds.Feed fetched;
                        try {
                            fetched = Opds.load(address,target,username,secret,request,
                                    false,false,Opds.MAX_XML_BYTES,10_000);
                        } catch (Exception unavailable) { fetched = null; }
                        Opds.Feed result = fetched;
                        completeCatalogLoad(request,() -> {
                            if (result != null) {
                                try {
                                    if (!result.title.trim().isEmpty()) updated.put("name",result.title.trim());
                                    if (!result.icon.isEmpty()) updated.put("feedIcon",result.icon);
                                } catch (org.json.JSONException ignored) {}
                            }
                            sources.add(updated);
                            save();
                            back.pop().run();
                        });
                    });
                    return;
                }
                if (existing == null) sources.add(updated);
                else sources.set(sources.indexOf(existing),updated);
                save();
                back.pop().run();
            } catch (org.json.JSONException e) {
                android.util.Log.e("ShelfActivity","Could not update catalog",e);
            }
        };
        paginateForm(new int[]{0});
        formPager.addFieldNotice(url,linkNotice);
        android.text.TextWatcher linkNoticeWatcher = new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s,int start,int count,int after) {}
            @Override public void onTextChanged(CharSequence s,int start,int before,int count) {
                updateLinkNotice.run();
            }
            @Override public void afterTextChanged(android.text.Editable s) {}
        };
        url.addTextChangedListener(linkNoticeWatcher);
        user.addTextChangedListener(linkNoticeWatcher);
        updateLinkNotice.run();
        if (existing == null) {
            revealFormField(url);
            showFormKeyboard(url);
        }
    }

    private void renderCatalogIcon(ImageView icon,JSONObject source,boolean useDefault) {
        Object request = new Object();
        icon.setTag(request);
        icon.clearColorFilter();
        String url = source.optString("feedIcon");
        if (useDefault || url.isEmpty()) {
            icon.setImageResource(R.drawable.blank_catalog_md);
            tintArtwork(icon,R.drawable.blank_catalog_md);
            return;
        }
        icon.setImageResource(R.drawable.blank_catalog_md);
        tintArtwork(icon,R.drawable.blank_catalog_md);
        loadArtwork(source,url,false,true,bitmap -> {
            if (icon.getTag() != request) return;
            if (bitmap == null) return;
            if (icon instanceof PlaceholderArtwork) ((PlaceholderArtwork)icon).placeholder = false;
            icon.clearColorFilter();
            icon.setImageBitmap(bitmap);
        });
    }

    private TextView configScreen(String title, String subtitle, int icon) {
        screen(title);
        ImageView art = new ImageView(this);
        art.setImageResource(icon);
        art.setPadding(dp(7),dp(6),dp(7),dp(6));
        art.setColorFilter(ink);
        addToolbarIcon(art,1);
        LinearLayout band = new LinearLayout(this);
        band.setOrientation(LinearLayout.VERTICAL);
        strip(band);
        TextView caption = label(subtitle,14);
        caption.setGravity(android.view.Gravity.CENTER);
        band.addView(caption,new LinearLayout.LayoutParams(-1,textControlHeight(30,18)));
        divider(band);
        chrome.addView(band,2);
        body.setPadding(dp(10),0,dp(10),0);
        body.setFocusableInTouchMode(true);
        body.requestFocus();
        footer.removeAllViews();
        return caption;
    }

    private void paginateForm(int[] currentPage) {
        formPager = new FormPager(currentPage);
    }

    private void revealFormField(View field) {
        if (formPager != null) formPager.reveal(field);
        field.requestFocus();
    }

    private void configureFieldNavigation(boolean nextOnIme,EditText... fields) {
        for (EditText field : fields) field.setId(View.generateViewId());
        for (int i = 0; i < fields.length; i++) {
            EditText field = fields[i];
            EditText next = i+1 < fields.length ? fields[i+1] : null;
            int nextId = next == null ? View.NO_ID : next.getId();
            field.setNextFocusDownId(nextId);
            field.setNextFocusForwardId(nextId);
            boolean advance = nextOnIme && next != null;
            field.setImeOptions(advance ? android.view.inputmethod.EditorInfo.IME_ACTION_NEXT
                    : android.view.inputmethod.EditorInfo.IME_ACTION_DONE);
            field.setOnEditorActionListener((view,action,event) -> {
                if (action == android.view.inputmethod.EditorInfo.IME_ACTION_NEXT && advance) {
                    revealFormField(next);
                    return true;
                }
                if (action == android.view.inputmethod.EditorInfo.IME_ACTION_DONE) {
                    hideKeyboard();
                    body.requestFocus();
                    return true;
                }
                return false;
            });
        }
    }

    private final class FormPager {
        final ScrollView host = scroll;
        final LinearLayout form = body;
        final LinearLayout bar = footer;
        final List<LinearLayout> rows = new ArrayList<>();
        final int[] page;
        final int[] rowPages;
        final TextView indicator = label("",14);
        int pageCount = 1;
        int measuredWidth = -1;
        int measuredHeight = -1;

        final boolean centered;

        FormPager(int[] currentPage) {
            this(currentPage,false);
        }

        FormPager(int[] currentPage,boolean centered) {
            this.centered = centered;
            page = currentPage;
            rowPages = new int[form.getChildCount()];
            for (int i = 0; i < rowPages.length; i++) {
                View row = form.getChildAt(i);
                android.view.ViewGroup.LayoutParams params = row.getLayoutParams();
                form.removeViewAt(i);
                LinearLayout slot = new LinearLayout(ShelfActivity.this);
                slot.setOrientation(LinearLayout.VERTICAL);
                if (centered) slot.setGravity(android.view.Gravity.CENTER_HORIZONTAL);
                slot.addView(row,params);
                form.addView(slot,i,new LinearLayout.LayoutParams(-1,-2));
                rows.add(slot);
            }
            host.setVerticalScrollBarEnabled(false);
            bar.removeAllViews();
            ImageButton previous = iconButton(R.drawable.page_previous,"Previous page",() -> turn(-1));
            ImageButton next = iconButton(R.drawable.page_next,"Next page",() -> turn(1));
            previous.setOnLongClickListener(v -> { show(0); return true; });
            next.setOnLongClickListener(v -> { show(pageCount-1); return true; });
            indicator.setGravity(android.view.Gravity.CENTER);
            addPageControls(bar,previous,indicator,next);
            flipPage = this::turn;
            host.getViewTreeObserver().addOnPreDrawListener(() -> {
                if (formPager != this || host.getWidth() == 0 || host.getHeight() == 0
                        || measuredWidth == host.getWidth() && measuredHeight == host.getHeight()) return true;
                measuredWidth = host.getWidth();
                measuredHeight = host.getHeight();
                reflow();
                return false;
            });
        }

        void reflow() {
            if (formPager != this || host.getWidth() == 0 || host.getHeight() == 0) return;
            int width = host.getWidth() - form.getPaddingLeft() - form.getPaddingRight();
            if (centered) {
                boolean portrait = getResources().getConfiguration().orientation == Configuration.ORIENTATION_PORTRAIT;
                int padding = Math.min(dp(portrait ? 16 : 8),Math.max(0,(host.getHeight()-dp(80))/2));
                form.setPadding(form.getPaddingLeft(),padding,form.getPaddingRight(),padding);
            }
            int height = host.getHeight() - form.getPaddingBottom() - (centered ? form.getPaddingTop() : 0);
            int availableWidth = View.MeasureSpec.makeMeasureSpec(Math.max(0,width),View.MeasureSpec.EXACTLY);
            int naturalHeight = View.MeasureSpec.makeMeasureSpec(0,View.MeasureSpec.UNSPECIFIED);
            int number = 0;
            int used = 0;
            int topInset = 0;
            int gapIndex = -1;
            int gapHeight = 0;
            for (int i = 0; i < rows.size(); i++) {
                LinearLayout slot = rows.get(i);
                View row = slot.getChildAt(0);
                rowPages[i] = -1;
                if (row.getVisibility() == View.GONE) continue;
                if (centered && row instanceof ImageView) {
                    LinearLayout.LayoutParams artwork = (LinearLayout.LayoutParams)row.getLayoutParams();
                    int artworkHeight = Math.max(0,Math.min(artwork.width,height-artwork.bottomMargin));
                    if (artwork.height != artworkHeight) {
                        artwork.height = artworkHeight;
                        row.setLayoutParams(artwork);
                    }
                }
                slot.measure(availableWidth,naturalHeight);
                int size = slot.getMeasuredHeight();
                if (row.getClass() == View.class) {
                    gapIndex = i;
                    gapHeight = size;
                    continue;
                }
                int required = size;
                if (row instanceof SettingsTabs && i+1 < rows.size()) {
                    LinearLayout next = rows.get(i+1);
                    next.measure(availableWidth,naturalHeight);
                    required += next.getMeasuredHeight();
                }
                if (used > 0 && topInset + used + gapHeight + required > height) {
                    number++;
                    used = 0;
                }
                if (used == 0) topInset = centered || row instanceof SettingsTabs ? 0 : dp(5);
                if (used > 0 && gapIndex >= 0) {
                    rowPages[gapIndex] = number;
                    used += gapHeight;
                }
                gapIndex = -1;
                gapHeight = 0;
                rowPages[i] = number;
                used += size;
            }
            pageCount = number+1;
            int focusedPage = getCurrentFocus() instanceof EditText ? pageOf(getCurrentFocus()) : -1;
            show(focusedPage >= 0 ? focusedPage : Math.min(page[0],pageCount-1));
        }

        int pageOf(View field) {
            int slot = slotOf(field);
            return slot < 0 ? -1 : rowPages[slot];
        }

        private int slotOf(View field) {
            for (android.view.ViewParent parent = field.getParent(); parent instanceof View; parent = parent.getParent()) {
                int slot = rows.indexOf(parent);
                if (slot >= 0) return slot;
            }
            return -1;
        }

        void addFieldNotice(View field,TextView notice) {
            int slot = slotOf(field);
            if (slot >= 0) rows.get(slot).addView(notice,new LinearLayout.LayoutParams(-1,-2));
        }

        void reveal(View field) {
            int target = pageOf(field);
            if (target >= 0) show(target);
        }

        void turn(int direction) {
            if (pageCount > 1) show(Math.floorMod(page[0]+direction,pageCount));
        }

        void show(int target) {
            View focus = getCurrentFocus();
            if (focus instanceof EditText && pageOf(focus) != target) {
                hideKeyboard();
                form.requestFocus();
            }
            page[0] = target;
            boolean firstItem = true;
            boolean startsWithTabs = false;
            for (int i = 0; i < rows.size(); i++) {
                LinearLayout slot = rows.get(i);
                boolean visible = rowPages[i] == target;
                slot.setVisibility(visible ? View.VISIBLE : View.GONE);
                View row = slot.getChildAt(0);
                if (visible && firstItem && row instanceof SettingsTabs) startsWithTabs = true;
                if (visible && row.getClass() != View.class) firstItem = false;
            }
            if (!centered) form.setPadding(form.getPaddingLeft(),startsWithTabs ? 0 : dp(5),
                    form.getPaddingRight(),form.getPaddingBottom());
            if (settingsSectionDivider != null) settingsSectionDivider.setVisibility(
                    startsWithTabs ? View.GONE : View.VISIBLE);
            for (int i = 0; i < bar.getChildCount(); i++)
                bar.getChildAt(i).setVisibility(pageCount > 1 ? View.VISIBLE : View.INVISIBLE);
            indicator.setText((target+1)+"/"+pageCount);
            host.scrollTo(0,0);
        }
    }

    private EditText inlineConfigField(LinearLayout form,String title,String value,int type) {
        EditText edit = configurationInput("",value,type);
        configurationFieldRow(form,title,edit);
        return edit;
    }

    private void addConfigurationRow(LinearLayout form,LinearLayout row) {
        form.addView(row,new LinearLayout.LayoutParams(-1,settingsLineHeight()));
    }

    private void configurationFieldRow(LinearLayout form,String title,View field) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(android.view.Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams labelSpace = new LinearLayout.LayoutParams(-2,-2);
        labelSpace.setMarginEnd(dp(10));
        row.addView(settingsCaption(title),labelSpace);
        row.addView(field,new LinearLayout.LayoutParams(0,settingsChoiceHeight(),1));
        addConfigurationRow(form,row);
    }

    private int secondaryFieldGap() {
        return dp(5);
    }

    private void addOrientationDependentField(LinearLayout form,String title,View field) {
        LinearLayout.LayoutParams labelSpace = new LinearLayout.LayoutParams(-2,-2);
        LinearLayout.LayoutParams fieldSpace = new LinearLayout.LayoutParams(0,settingsChoiceHeight(),1);
        LinearLayout row = new LinearLayout(this) {
            @Override protected void onMeasure(int widthSpec,int heightSpec) {
                boolean portrait = getResources().getConfiguration().orientation
                        == android.content.res.Configuration.ORIENTATION_PORTRAIT;
                setOrientation(portrait ? VERTICAL : HORIZONTAL);
                setMinimumHeight(portrait ? 0 : settingsLineHeight());
                int verticalSpace = portrait ? settingsLineHeight() - settingsChoiceHeight() : 0;
                setPadding(0,verticalSpace/2,0,verticalSpace-verticalSpace/2);
                labelSpace.width = portrait ? -1 : -2;
                labelSpace.setMarginEnd(portrait ? 0 : dp(10));
                labelSpace.resolveLayoutDirection(getLayoutDirection());
                fieldSpace.width = portrait ? -1 : 0;
                fieldSpace.weight = portrait ? 0 : 1;
                fieldSpace.topMargin = portrait ? secondaryFieldGap() : 0;
                super.onMeasure(widthSpec,heightSpec);
            }
        };
        row.setGravity(android.view.Gravity.CENTER_VERTICAL);
        row.addView(settingsCaption(title),labelSpace);
        row.addView(field,fieldSpace);
        form.addView(row,new LinearLayout.LayoutParams(-1,-2));
    }

    private LinearLayout addChoiceRow(LinearLayout form,String title,Button choice,boolean wideInPortrait) {
        LinearLayout row = new LinearLayout(this) {
            @Override protected void onMeasure(int widthSpec,int heightSpec) {
                if (MeasureSpec.getMode(widthSpec) != MeasureSpec.UNSPECIFIED) {
                    int available = MeasureSpec.getSize(widthSpec)-getPaddingLeft()-getPaddingRight()-dp(10);
                    int labelMinimum = Math.min(dp(72),Math.max(0,available/3));
                    int maxWidth = Math.max(0,available-labelMinimum);
                    boolean portrait = getResources().getConfiguration().orientation
                            == android.content.res.Configuration.ORIENTATION_PORTRAIT;
                    int minWidth = wideInPortrait && portrait ? Math.max(0,available/2) : 0;
                    if (choice.getMinWidth() != minWidth) choice.setMinWidth(minWidth);
                    if (choice.getMaxWidth() != maxWidth) choice.setMaxWidth(maxWidth);
                }
                super.onMeasure(widthSpec,heightSpec);
            }
        };
        row.setGravity(android.view.Gravity.CENTER_VERTICAL);
        TextView caption = wideInPortrait ? label(title,16) : settingsCaption(title);
        LinearLayout.LayoutParams labelSpace = new LinearLayout.LayoutParams(0,-2,1);
        labelSpace.setMarginEnd(dp(10));
        row.addView(caption,labelSpace);
        choice.setMinWidth(0);
        choice.setMinimumWidth(0);
        if (wideInPortrait) {
            row.addView(choice,new LinearLayout.LayoutParams(-2,settingsChoiceHeight()));
            form.addView(row,new LinearLayout.LayoutParams(-1,-2));
        } else {
            choice.setGravity(android.view.Gravity.CENTER);
            row.addView(choice,new LinearLayout.LayoutParams(-2,settingsChoiceHeight()));
            addConfigurationRow(form,row);
        }
        return row;
    }

    private LinearLayout nameFieldRow(LinearLayout form) {
        LinearLayout field = new LinearLayout(this);
        field.setGravity(android.view.Gravity.CENTER_VERTICAL);
        configurationFieldRow(form,"Name",field);
        return field;
    }

    private void addConfigurationIcon(LinearLayout row,ImageView icon) {
        int height = settingsChoiceHeight();
        LinearLayout.LayoutParams space = new LinearLayout.LayoutParams(
                Math.round(height*30f/29),height);
        space.leftMargin = dp(10);
        row.addView(icon,space);
    }

    private EditText configurationInput(String hint,String value,int type) {
        return styledInput(hint,value,type);
    }

    private EditText styledInput(String hint, String value, int type) {
        EditText edit = new PositionedEditText(body.isFocusableInTouchMode());
        edit.setInputType(type);
        edit.setSingleLine();
        edit.setText(value);
        edit.setHint(local(hint));
        setScaledTextSize(edit,15);
        edit.setTypeface(android.graphics.Typeface.DEFAULT);
        edit.setGravity(android.view.Gravity.START | android.view.Gravity.CENTER_VERTICAL);
        edit.setTextColor(ink);
        edit.setHintTextColor(inactiveColor());
        android.graphics.drawable.GradientDrawable cursor = new android.graphics.drawable.GradientDrawable();
        cursor.setColor(ink);
        cursor.setSize(dp(2),dp(20));
        edit.setTextCursorDrawable(cursor);
        edit.setPadding(dp(5),0,dp(5),0);
        edit.setBackground(outline(0xffaaaaaa,4));
        edit.setOnFocusChangeListener((v,focused) -> edit.setBackground(outline(focused ? ink : 0xffaaaaaa,4)));
        return edit;
    }

    private final class PositionedEditText extends EditText {
        private final boolean endOnFocus;
        private boolean handlingTouch;

        PositionedEditText(boolean endOnFocus) {
            super(ShelfActivity.this);
            this.endOnFocus = endOnFocus;
        }

        @Override public boolean onTouchEvent(android.view.MotionEvent event) {
            handlingTouch = true;
            try {
                int offset = event.getActionMasked() == android.view.MotionEvent.ACTION_DOWN
                        && isEnabled() && getKeyListener() != null
                        ? getOffsetForPosition(event.getX(),event.getY()) : -1;
                boolean handled = super.onTouchEvent(event);
                if (handled && offset >= 0 && offset <= length() && requestFocus()) setSelection(offset);
                return handled;
            } finally {
                handlingTouch = false;
            }
        }

        @Override protected void onFocusChanged(boolean focused,int direction,android.graphics.Rect previouslyFocusedRect) {
            boolean moveToEnd = focused && endOnFocus && !handlingTouch;
            if (moveToEnd) setSelection(length());
            super.onFocusChanged(focused,direction,previouslyFocusedRect);
            if (moveToEnd && (getSelectionStart() != length() || getSelectionEnd() != length())) setSelection(length());
        }
    }

    private android.graphics.drawable.GradientDrawable outline(int border,int corner) {
        android.graphics.drawable.GradientDrawable drawable = new android.graphics.drawable.GradientDrawable();
        drawable.setColor(panel);
        drawable.setCornerRadius(dp(corner));
        drawable.setStroke(dp(1),border);
        return drawable;
    }

    private android.graphics.drawable.Drawable buttonFrame(int border) {
        return buttonFrame(border,true);
    }

    private android.graphics.drawable.Drawable buttonFrame(int border,boolean shadeOnPress) {
        android.graphics.drawable.GradientDrawable normal = outline(border,4);
        normal.setColor(Color.TRANSPARENT);
        android.graphics.drawable.GradientDrawable focused = outline(ink,4);
        focused.setColor(Color.TRANSPARENT);
        android.graphics.drawable.StateListDrawable background = new android.graphics.drawable.StateListDrawable();
        android.graphics.drawable.Drawable pressedBackground = focused;
        if (shadeOnPress) {
            android.graphics.drawable.GradientDrawable pressed = outline(ink,4);
            pressed.setColor(ink == Color.BLACK ? 0x22000000 : 0x33ffffff);
            pressedBackground = pressed;
            if (ink == Color.BLACK) {
                pressed.setColor(Color.TRANSPARENT);
                pressedBackground = new android.graphics.drawable.LayerDrawable(new android.graphics.drawable.Drawable[]{
                        new android.graphics.drawable.InsetDrawable(getDrawable(R.drawable.header_gray),dp(1)),pressed});
            }
        }
        background.addState(new int[]{android.R.attr.state_pressed},pressedBackground);
        background.addState(new int[]{android.R.attr.state_focused},focused);
        background.addState(new int[]{android.R.attr.state_activated},focused);
        background.addState(new int[0],normal);
        return background;
    }

    private android.graphics.drawable.Drawable pressedOutline() {
        android.graphics.drawable.GradientDrawable frame = outline(ink,4);
        frame.setColor(Color.TRANSPARENT);
        android.graphics.drawable.StateListDrawable background = new android.graphics.drawable.StateListDrawable();
        background.addState(new int[]{android.R.attr.state_pressed},frame);
        background.addState(new int[0],new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
        return background;
    }

    private Button formButton(String name, Runnable click) {
        Button view = button(name,click);
        setScaledTextSize(view,15);
        view.setTypeface(android.graphics.Typeface.DEFAULT);
        view.setGravity(android.view.Gravity.START | android.view.Gravity.CENTER_VERTICAL);
        view.setPadding(dp(5),0,dp(5),0);
        view.setMinHeight(0);
        view.setMinimumHeight(0);
        return view;
    }

    private Button choiceField(String name,Runnable click) {
        Button choice = formButton(name,click);
        choice.setStateListAnimator(null);
        choice.setBackground(buttonFrame(0xffaaaaaa,false));
        choice.setSingleLine(true);
        choice.setEllipsize(android.text.TextUtils.TruncateAt.END);
        choice.setPadding(dp(5),0,dp(5),0);
        return choice;
    }

    private Button menuChoiceField(String name,Runnable click) {
        Button choice = choiceField(name,click);
        choice.setPadding(dp(10),0,dp(10),0);
        return choice;
    }

    private AlertDialog.Builder dialogs(String title) {
        return new AlertDialog.Builder(nativeTextContext(),!darkTheme()
                ? android.R.style.Theme_Material_Light_Dialog_Alert : android.R.style.Theme_Material_Dialog_Alert) {
            @Override public AlertDialog show() {
                AlertDialog dialog = create();
                if (dialog.getWindow() != null) {
                    dialog.getWindow().setWindowAnimations(0);
                    dialog.getWindow().setBackgroundDrawable(outline(ink,4));
                }
                dialog.show();
                ListView choices = dialog.getListView();
                if (choices != null) {
                    choices.setDivider(new android.graphics.drawable.ColorDrawable(ink));
                    choices.setDividerHeight(dp(1));
                }
                for (int id : new int[]{-1,-2,-3}) {
                    Button action = dialog.getButton(id);
                    if (action != null) {
                        action.setTextColor(ink);
                        action.setAllCaps(false);
                        action.setBackgroundColor(Color.TRANSPARENT);
                        action.setStateListAnimator(null);
                        action.setForeground(pressedOutline());
                    }
                }
                int titleId = getResources().getIdentifier("alertTitle","id","android");
                TextView heading = dialog.findViewById(titleId);
                if (heading != null) {
                    strip(heading);
                    heading.setPadding(dp(12),dp(6),dp(12),dp(6));
                    heading.setTextColor(ink);
                }
                return dialog;
            }
        }.setTitle(title == null ? null : local(title));
    }

    private void hideKeyboard() {
        View focus = getCurrentFocus();
        if (focus != null) ((android.view.inputmethod.InputMethodManager)getSystemService(INPUT_METHOD_SERVICE))
                .hideSoftInputFromWindow(focus.getWindowToken(),0);
    }

    private void configureSource(JSONObject source) {
        if (source.has("tree")) editLibrary(source);
        else if (source.has("url")) edit(source,source.optString("section"));
        else if (source.has("group")) editSection(source);
    }

    private void editSection(JSONObject source) {
        back.push(this::home);
        configScreen("Configuration","Catalog section",R.drawable.button_edit);
        addToolbarIcon(iconButton(R.drawable.button_delete,"Remove",() -> confirmRemove(source)));
        EditText name = inlineConfigField(body,"Name",source.optString("name"),1);
        configureFieldNavigation(false,name);
        finishConfiguration = () -> {
            String value = name.getText().toString().trim();
            if (value.isEmpty()) {
                revealFormField(name);
                name.setError(local("Name"));
                return;
            }
            try {
                source.put("name",value);
                save();
                hideKeyboard();
                back.pop().run();
            } catch (org.json.JSONException error) { toastError(R.string.error_create_section); }
        };
        paginateForm(new int[]{0});
    }

    private void editLibrary(JSONObject source) {
        back.push(this::home);
        configScreen("Configuration","Library",R.drawable.button_edit);
        LinearLayout nameRow = nameFieldRow(body);
        EditText name = configurationInput("",source.optString("name",local("Library")),1);
        nameRow.addView(name,new LinearLayout.LayoutParams(0,settingsChoiceHeight(),1));
        ImageView libraryIcon = new ImageView(this);
        String tree = source.optString("tree");
        boolean configured = !tree.isEmpty();
        String card = source.optString("card",sdCardId(Uri.parse(tree)));
        boolean sd = !card.isEmpty();
        libraryIcon.setImageResource(sd ? R.drawable.memory_card_md : R.drawable.ic_reader_md);
        libraryIcon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        if (ink == Color.WHITE) libraryIcon.setColorFilter(ink);
        addConfigurationIcon(nameRow,libraryIcon);
        EditText description = inlineConfigField(body,"Description",source.optString("description",defaultLibraryDescription(card)),1);
        configureFieldNavigation(false,name,description);
        Button folder = choiceField("Choose a folder",() -> {});
        if (configured) {
            Uri folderUri = Uri.parse(tree);
            String documentId = DocumentsContract.getTreeDocumentId(folderUri);
            folder.setText(documentId.startsWith("primary:") ?
                    local("Internal storage")+" / "+documentId.substring("primary:".length()) : documentId);
        }
        addOrientationDependentField(body,"Save folder",folder);
        CheckBox byAuthor = configCheck("Folders by author",source.optBoolean("authorFolders",true));
        String[] ordering = {"Not specified","Last name first","Last name last"};
        int[] order = {source.optInt("folderAuthorOrder",1)};
        Button author = menuChoiceField(ordering[order[0]],() -> {});
        String[] folderChoices = {"Last name first","Last name last"};
        author.setOnClickListener(v -> showChoices(author,folderChoices,choice -> {
            order[0] = choice+1;
            author.setText(local(folderChoices[choice]));
        }));
        LinearLayout authorSettings = addChoiceRow(body,"Author name order in folder names",author,false);
        authorSettings.setVisibility(byAuthor.isChecked() ? View.VISIBLE : View.GONE);
        byAuthor.setOnCheckedChangeListener((view,checked) -> {
            authorSettings.setVisibility(checked ? View.VISIBLE : View.GONE);
            if (formPager != null) formPager.reflow();
        });
        String mainTree = data.getString("mainLibrary","");
        CheckBox main = configCheck("Main library",configured ? tree.equals(mainTree) : !sd && mainTree.isEmpty(),true);
        java.util.function.Consumer<Boolean> saveConfiguration = choosingFolder -> {
            String title = name.getText().toString().trim();
            if (title.isEmpty()) title = local("Library");
            try {
                JSONObject values = choosingFolder ? new JSONObject() : source;
                values.put("name",title);
                values.put("description",description.getText().toString().trim());
                values.put("authorFolders",byAuthor.isChecked());
                values.put("folderAuthorOrder",order[0]);
                if (choosingFolder) {
                    values.put("makeMain",main.isChecked());
                    hideKeyboard();
                    pickLibraryFolder(source,values);
                    return;
                }
                if (main.isChecked() && !tree.equals(data.getString("mainLibrary",""))) {
                    data.edit().putString("mainLibrary",tree).apply();
                    homePage[0] = 0;
                }
                save();
                hideKeyboard();
                back.pop().run();
            } catch (Exception error) { toastError(R.string.error_edit_description); }
        };
        if (configured) finishConfiguration = () -> saveConfiguration.accept(false);
        folder.setOnClickListener(v -> saveConfiguration.accept(true));
        paginateForm(new int[]{0});
    }

    private CheckBox configCheck(String text,boolean checked) {
        return configCheck(text,checked,false);
    }

    private CheckBox configCheck(String text,boolean checked,boolean selectOnly) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(android.view.Gravity.CENTER_VERTICAL);
        addConfigurationRow(body,row);
        CheckBox check = new CheckBox(this) {
            @Override public void toggle() {
                if (!selectOnly || !isChecked()) super.toggle();
            }
        };
        check.setBackground(null);
        check.setButtonDrawable(R.drawable.check_box_button);
        check.setContentDescription(local(text));
        check.setButtonTintList(android.content.res.ColorStateList.valueOf(ink));
        check.setChecked(checked);
        check.setPadding(0,0,0,0);
        check.setMinimumHeight(0);
        check.setMinimumWidth(0);
        TextView caption = settingsCaption(text);
        caption.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        row.addView(caption,new LinearLayout.LayoutParams(0,-2,1));
        row.addView(check,new LinearLayout.LayoutParams(dp(24),dp(30)));
        row.setOnClickListener(v -> check.toggle());
        return check;
    }

    private void confirmRemove(JSONObject source) {
        confirmDelete(source.has("url") ? "catalog" : source.has("tree") ? "library" : "section",source.optString("name"),() -> {
                    if (source.has("group")) {
                        String id = source.optString("group");
                        sources.removeIf(item -> id.equals(item.optString("section")));
                    }
                    sources.remove(source);
                    ensureMainLibrary();
                    save();
                    pruneLibraryPermissions();
                    home();
        });
    }

    private boolean backToHome() {
        Runnable rootScreen = back.getLast();
        back.clear();
        back.push(rootScreen);
        onBackPressed();
        return true;
    }

    private interface Answer { void accept(String value); }
    private void ask(String title, String value, Answer answer) {
        EditText input = styledInput("",value,1);
        dialogs(null).setTitle(local(title)).setView(input).setNegativeButton(local("Cancel"),null)
                .setPositiveButton("OK",(d,w) -> {
                    String result = input.getText().toString().trim();
                    if (!result.isEmpty()) answer.accept(result);
                }).show();
    }

    private void pickLibraryFolder(JSONObject source) {
        pickLibraryFolder(source,null);
    }

    private void pickLibraryFolder(JSONObject source,JSONObject configuration) {
        String tree = source.optString("tree");
        String card = source.optString("card");
        String authority = "com.android.externalstorage.documents";
        Uri initialFolder = DocumentsContract.buildDocumentUri(authority,card.isEmpty() ? "primary:" : card + ":");
        if (!tree.isEmpty()) {
            Uri treeUri = Uri.parse(tree);
            initialFolder = DocumentsContract.buildDocumentUri(treeUri.getAuthority(),
                    DocumentsContract.getTreeDocumentId(treeUri));
        }
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                .putExtra(DocumentsContract.EXTRA_INITIAL_URI,initialFolder);
        replacingLibrary = sources.indexOf(source);
        returnToLibraryConfiguration = configuration != null;
        pendingLibrary = configuration != null ? configuration.toString()
                : replacingLibrary < 0 ? source.toString() : null;
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        try { startActivityForResult(intent,20); }
        catch (android.content.ActivityNotFoundException error) { toastError(R.string.error_folder_picker); }
    }

    @Override protected void onActivityResult(int request, int result, Intent intent) {
        super.onActivityResult(request,result,intent);
        if (request == REQUEST_UPDATE_PERMISSION) {
            Runnable install = pendingUpdateInstall;
            pendingUpdateInstall = null;
            if (install != null && getPackageManager().canRequestPackageInstalls()) install.run();
            return;
        }
        if (request != 20) return;
        int libraryIndex = replacingLibrary;
        String pending = pendingLibrary;
        boolean reopenConfiguration = returnToLibraryConfiguration;
        replacingLibrary = -1;
        pendingLibrary = null;
        returnToLibraryConfiguration = false;
        if (result != RESULT_OK || intent == null || intent.getData() == null) return;
        try {
            Uri tree = intent.getData();
            int flags = intent.getFlags() & (Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            getContentResolver().takePersistableUriPermission(tree,flags);
            invalidateLibraryIndex(tree);
            Uri previousToDiscard = null;
            JSONObject library;
            JSONObject values = pending == null ? new JSONObject() : new JSONObject(pending);
            boolean makeMain = values.optBoolean("makeMain");
            values.remove("makeMain");
            if (libraryIndex >= 0 && libraryIndex < sources.size()) {
                library = sources.get(libraryIndex);
                for (java.util.Iterator<String> keys = values.keys(); keys.hasNext();) {
                    String key = keys.next();
                    library.put(key,values.get(key));
                }
                String previous = library.optString("tree");
                library.put("tree",tree.toString());
                if (!previous.isEmpty() && !previous.equals(tree.toString())
                        && sources.stream().noneMatch(source -> previous.equals(source.optString("tree"))))
                    previousToDiscard = Uri.parse(previous);
                makeMain |= previous.equals(data.getString("mainLibrary",""));
            } else {
                library = values;
                library.remove("card");
                if (!library.has("name")) library.put("name",local("Library"));
                if (!library.has("description")) library.put("description",defaultLibraryDescription(sdCardId(tree)));
                library.put("tree",tree.toString());
                sources.add(library);
            }
            if (makeMain) {
                data.edit().putString("mainLibrary",tree.toString()).apply();
                homePage[0] = 0;
            }
            ensureMainLibrary();
            save();
            if (previousToDiscard != null) discardPreviousLibrary(previousToDiscard);
            pruneLibraryPermissions();
            if (reopenConfiguration) {
                back.clear();
                editLibrary(library);
            } else home();
            if (previousToDiscard != null) queueLibraryDiscard(previousToDiscard);
        } catch (Exception e) { toastError(R.string.error_folder_access); }
    }

    private boolean authorizationEnabled(JSONObject source) {
        return source.optBoolean("authorization",!source.optString("user").isEmpty());
    }

    private boolean isLocalCatalog(JSONObject source) {
        String allowed = source.optString("localOrigin");
        return !allowed.isEmpty() && allowed.equals(Opds.originKey(Opds.address(source.optString("url"))));
    }

    private void pruneLibraryPermissions() {
        if (!activeDownloads.isEmpty()) return;
        java.util.Set<Uri> libraries = new java.util.HashSet<>();
        for (JSONObject source : sources) {
            if (source.has("tree")) libraries.add(treeGrant(Uri.parse(source.optString("tree"))));
        }
        java.util.Set<Uri> downloads = new java.util.HashSet<>();
        for (java.util.Map.Entry<String,?> entry : data.getAll().entrySet()) {
            if (entry.getKey().startsWith("download:") && entry.getValue() instanceof String)
                downloads.add(treeGrant(Uri.parse((String)entry.getValue())));
        }
        for (android.content.UriPermission permission : getContentResolver().getPersistedUriPermissions()) {
            Uri uri = permission.getUri();
            Uri tree = treeGrant(uri);
            if (tree == null || libraries.contains(tree)) continue;
            int release = permission.isWritePermission() ? Intent.FLAG_GRANT_WRITE_URI_PERMISSION : 0;
            if (permission.isReadPermission() && !downloads.contains(tree))
                release |= Intent.FLAG_GRANT_READ_URI_PERMISSION;
            if (release != 0) {
                try { getContentResolver().releasePersistableUriPermission(uri,release); }
                catch (SecurityException alreadyReleased) { /* Another activity may have released it. */ }
            }
        }
    }

    private static Uri treeGrant(Uri uri) {
        return DocumentsContract.isTreeUri(uri) && uri.getAuthority() != null
                ? DocumentsContract.buildTreeDocumentUri(uri.getAuthority(),DocumentsContract.getTreeDocumentId(uri))
                : null;
    }

    private void migrateCatalogPasswords() {
        boolean changed = false;
        boolean failed = false;
        for (JSONObject source : sources) {
            if (!source.has("password")) continue;
            String password = source.optString("password");
            try {
                if (!password.isEmpty() && authorizationEnabled(source)) {
                    source.put("encryptedPassword",CatalogSecrets.encrypt(password,
                            Opds.originKey(Opds.address(source.optString("url")))));
                }
            } catch (Exception unavailable) {
                source.remove("encryptedPassword");
                source.remove("user");
                source.remove("authorization");
                failed = true;
            }
            source.remove("password");
            changed = true;
        }
        if (changed) save();
        if (failed) toastError(R.string.error_catalog_secret);
    }

    private String catalogUser(JSONObject source) {
        return authorizationEnabled(source) ? source.optString("user") : "";
    }

    private static java.net.URI catalogHttpAddress(String address) {
        try { return Opds.address(address); }
        catch (IllegalArgumentException invalid) { return null; }
    }

    private String catalogPassword(JSONObject source) throws Opds.RequestException {
        if (!authorizationEnabled(source)) return "";
        try {
            String address = source.optString("url");
            java.net.URI target = catalogHttpAddress(address);
            return CatalogSecrets.decrypt(source.optString("encryptedPassword"),
                    target == null ? address : Opds.originKey(target));
        } catch (Exception unavailable) {
            throw new Opds.RequestException(R.string.error_catalog_secret);
        }
    }

    private void feed(JSONObject source, String url) {
        feed(source,url,null,"");
    }

    private void feed(JSONObject source,String url,Opds.Link searchTemplate,String query) {
        feed(source,url,searchTemplate,query,null);
    }

    private void cancelCatalogLoad() {
        if (catalogRequest == null) return;
        catalogRequest.cancel();
        catalogTask.cancel(true);
        resetCatalogLoading.run();
        catalogRequest = null;
        catalogTask = null;
        resetCatalogLoading = null;
    }

    private void loadCatalog(Runnable reset, java.util.function.Consumer<Opds.Request> load) {
        cancelCatalogLoad();
        Opds.Request request = new Opds.Request();
        catalogRequest = request;
        resetCatalogLoading = reset;
        catalogTask = catalogWorker.submit(() -> load.accept(request));
    }

    private void completeCatalogLoad(Opds.Request request, Runnable complete) {
        runOnUiThread(() -> {
            if (request != catalogRequest || request.cancelled || isDestroyed() || isFinishing()) return;
            catalogRequest = null;
            catalogTask = null;
            resetCatalogLoading.run();
            resetCatalogLoading = null;
            complete.run();
        });
    }

    private void feed(JSONObject source,String url,Opds.Link searchTemplate,String query,CatalogPages retained) {
        TextView loadingSubtitle;
        if (retained == null) {
            screenWithDisplayTitle(query.isEmpty() ? source.optString("name") : local("Search"),true);
            String status = query.isEmpty() ? "Loading" : "Search";
            loadingSubtitle = addSubtitle(local(status));
            animateLoadingHeading(loadingSubtitle,status);
            ImageView icon = publicationArtwork(R.drawable.blank_catalog_md);
            addToolbarIcon(icon,1);
            renderCatalogIcon(icon,source,source.optBoolean("defaultIcon"));
            addCatalogSettings(() -> feed(source,url,searchTemplate,query));
        } else {
            if (retained.refreshing) return;
            cancelCatalogLoad();
            retained.refreshing = true;
            loadingSubtitle = retained.subtitle;
            updateCatalogLoading(retained);
        }
        int ticket = generation;
        loadCatalog(() -> { if (retained != null) retained.refreshing = false; }, request -> {
            try {
                java.net.URI origin = Opds.address(source.optString("url"));
                String user = catalogUser(source);
                String password = catalogPassword(source);
                Opds.Feed first = Opds.load(url,origin,user,password,request,
                        isLocalCatalog(source),!query.isEmpty(),Opds.MAX_XML_BYTES);
                completeCatalogLoad(request,() -> {
                    int activeTicket = retained == null ? ticket : retained.viewGeneration;
                    if (activeTicket != generation || isDestroyed()) return;
                    if (url.equals(source.optString("url")) && !first.icon.isEmpty()
                            && !first.icon.equals(source.optString("feedIcon"))) {
                        try { source.put("feedIcon",first.icon); save(); }
                        catch (org.json.JSONException ignored) {}
                    }
                    CatalogPages pages = new CatalogPages(first);
                    pages.visited.add(url);
                    drawFeed(source,url,pages,searchTemplate,query);
                });
            } catch (Exception e) {
                completeCatalogLoad(request,() -> {
                    if (retained == null) {
                        failure(ticket,e,loadingSubtitle);
                        return;
                    }
                    if (isDestroyed() || generation != retained.viewGeneration) return;
                    updateCatalogLoading(retained);
                    showCatalogLoadError(retained,e);
                });
            }
        });
    }

    private Opds.Link feedLink(Opds.Feed feed,String relation) {
        for (Opds.Link link : feed.links) {
            if (relation.equals(link.rel) && (!"next".equals(relation) || link.feed())) return link;
        }
        return null;
    }

    private static final class CatalogPages {
        static final int MAX_PAGES = 32;
        static final int MAX_ENTRIES = 10_000;
        static final long MAX_RESPONSE_BYTES = 16L * 1024 * 1024;
        final Opds.Feed first;
        Opds.Feed latest;
        final List<Opds.Entry> entries;
        final java.util.Map<Opds.Entry,String> entryPages = new java.util.IdentityHashMap<>();
        final java.util.Set<String> visited = new java.util.HashSet<>();
        final int[] index = {0};
        boolean loading;
        boolean refreshing;
        boolean limitReached;
        long responseBytes;
        int viewGeneration;
        TextView subtitle;
        TextView errorNotice;
        String loadError = "";
        String normalSubtitle;
        Runnable redraw;

        CatalogPages(Opds.Feed first) {
            this.first = first;
            latest = first;
            entries = new ArrayList<>(first.entries);
            responseBytes = first.responseBytes;
        }
    }

    private void updateCatalogLoading(CatalogPages pages) {
        body.setVisibility(pages.refreshing ? View.INVISIBLE : View.VISIBLE);
        footer.setVisibility(pages.refreshing ? View.INVISIBLE : View.VISIBLE);
        if (pages.loading || pages.refreshing) {
            pages.loadError = "";
            pages.errorNotice.setVisibility(View.GONE);
            animateLoadingHeading(pages.subtitle);
        } else {
            stopLoadingDots();
            pages.subtitle.setText(pages.normalSubtitle);
        }
    }

    private void loadNextCatalogPage(JSONObject source,CatalogPages pages,String query) {
        Opds.Link next = feedLink(pages.latest,"next");
        if (pages.loading || pages.refreshing || pages.limitReached || next == null || pages.visited.contains(next.url)) return;
        long remaining = CatalogPages.MAX_RESPONSE_BYTES - pages.responseBytes;
        if (pages.visited.size() >= CatalogPages.MAX_PAGES || pages.entries.size() >= CatalogPages.MAX_ENTRIES
                || remaining <= 0) {
            showCatalogLimit(pages);
            return;
        }
        pages.loading = true;
        updateCatalogLoading(pages);
        String origin = source.optString("url");
        loadCatalog(() -> pages.loading = false,request -> {
            try {
                String user = catalogUser(source);
                String password = catalogPassword(source);
                Opds.Feed result = Opds.load(next.url,Opds.address(origin),user,password,request,
                        isLocalCatalog(source),!query.isEmpty(),Math.min(remaining,Opds.MAX_XML_BYTES));
                completeCatalogLoad(request,() -> {
                    if (isDestroyed()) return;
                    if (pages.refreshing) return;
                    if (result.entries.size() > CatalogPages.MAX_ENTRIES - pages.entries.size()) {
                        updateCatalogLoading(pages);
                        showCatalogLimit(pages);
                        return;
                    }
                    pages.visited.add(next.url);
                    pages.latest = result;
                    pages.entries.addAll(result.entries);
                    pages.responseBytes += result.responseBytes;
                    for (Opds.Entry entry : result.entries) pages.entryPages.put(entry,next.url);
                    if (generation == pages.viewGeneration) pages.redraw.run();
                });
            } catch (Exception error) {
                completeCatalogLoad(request,() -> {
                    if (!isDestroyed() && generation == pages.viewGeneration && !pages.refreshing) {
                        updateCatalogLoading(pages);
                        if (error instanceof Opds.RequestException && remaining < Opds.MAX_XML_BYTES
                                && ((Opds.RequestException)error).resource == R.string.error_catalog_response_limit)
                            showCatalogLimit(pages);
                        else showCatalogLoadError(pages,error);
                    }
                });
            }
        });
    }

    private void showCatalogLimit(CatalogPages pages) {
        pages.limitReached = true;
        pages.loadError = localizedString(R.string.error_catalog_page_limit);
        pages.errorNotice.setText(pages.loadError);
        pages.errorNotice.setVisibility(View.VISIBLE);
    }

    private int pageRowCount(String scope,boolean gridEnabled) {
        int value = data.getInt("pageRows"+scope+(gridEnabled ? "Grid" : "List"),
                data.getInt("pageRows",gridEnabled ? 3 : 5));
        return gridEnabled ? clamp(value,GRID_DIMENSION_MIN,GRID_DIMENSION_MAX)
                : clamp(value,LIST_ROWS_MIN,LIST_ROWS_MAX);
    }

    private int pageColumnCount(String scope) {
        return clamp(data.getInt("columns"+scope,data.getInt("columns",2)),
                GRID_DIMENSION_MIN,GRID_DIMENSION_MAX);
    }

    private static int clamp(int value,int min,int max) {
        return Math.max(min,Math.min(max,value));
    }

    private void drawFeed(JSONObject source,String url,CatalogPages pages,Opds.Link searchTemplate,String query) {
        String sourceName = source.optString("name");
        screenWithDisplayTitle(query.isEmpty() ? sourceName : local("Search"),true);
        Runnable restore = () -> drawFeed(source,url,pages,searchTemplate,query);
        pages.viewGeneration = generation;
        pages.redraw = restore;
        catalogToolbar(source,pages,searchTemplate,query,restore,
                () -> feed(source,url,searchTemplate,query,pages));
        String subtitle = pages.latest.title;
        pages.normalSubtitle = query.isEmpty() ? (subtitle.isEmpty() ? sourceName : subtitle)
                : local("Search for")+" «"+query+"»";
        pages.subtitle = addSubtitle(pages.normalSubtitle);
        pages.errorNotice = literalLabel(pages.loadError,14);
        pages.errorNotice.setPadding(dp(10),dp(5),dp(10),dp(5));
        pages.errorNotice.setVisibility(pages.loadError.isEmpty() ? View.GONE : View.VISIBLE);
        chrome.addView(pages.errorNotice,chrome.indexOfChild(pageFrame),new LinearLayout.LayoutParams(-1,-2));
        List<Runnable> items = new ArrayList<>();
        for (Opds.Link link : pages.first.links) {
            if (link.facet()) items.add(() ->
                    catalogRow(source,null,link.title.isEmpty() ? "Filter" : link.title,() -> {
                        back.push(restore);
                        feed(source,link.url);
                    }));
        }
        for (Opds.Entry entry : pages.entries) {
            Runnable detail = () -> {
                back.push(restore);
                book(source,entry,pages,searchTemplate,query,pages.entryPages.getOrDefault(entry,url),
                        new int[]{-1},new int[]{0});
            };
            items.add(() -> catalogRow(source,entry,entry.title.isEmpty() ? "Untitled" : entry.title,() -> {
                if (entry.links.stream().noneMatch(Opds.Link::acquisition)) {
                    Opds.Link catalog = entry.singleLink(Opds.Link::navigation);
                    if (catalog != null) {
                        back.push(restore);
                        feed(source,catalog.url);
                        return;
                    }
                    Opds.Link page = entry.singleLink(Opds.Link::externalPage);
                    if (page != null && !entry.hasBookDetails()) {
                        open(Uri.parse(page.url),null);
                        return;
                    }
                }
                detail.run();
            }));
        }
        useLayout("Catalog");
        usePages(items.size(),pages.index,(start,end) -> {
            items.subList(start,end).forEach(Runnable::run);
            if (end == items.size()) loadNextCatalogPage(source,pages,query);
        });
        if (items.isEmpty()) body.addView(label("No entries",16));
    }

    private void catalogRow(JSONObject source,Opds.Entry entry,String title,Runnable open) {
        android.widget.FrameLayout item = new android.widget.FrameLayout(this);
        item.setFocusable(true);
        if (grid) item.setForeground(pressedOutline());
        item.setOnClickListener(v -> open.run());
        boolean gridItem = grid;
        LinearLayout content = new LinearLayout(this) {
            @Override protected void onMeasure(int widthSpec,int heightSpec) {
                if (!gridItem) {
                    resizeListArtwork((LinearLayout.LayoutParams)getChildAt(0).getLayoutParams(),heightSpec);
                }
                super.onMeasure(widthSpec,heightSpec);
            }
        };
        content.setOrientation(grid ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        content.setGravity(android.view.Gravity.CENTER_VERTICAL);
        item.addView(content,new android.widget.FrameLayout.LayoutParams(-1,-1));
        boolean publication = entry != null && (entry.links.stream().anyMatch(Opds.Link::acquisition)
                || (entry.hasBookDetails() && entry.singleLink(Opds.Link::navigation) == null));
        int artworkResource = publication ? R.drawable.blank_book_lg_artwork : R.drawable.book_stack_artwork;
        PlaceholderArtwork art = new PlaceholderArtwork(0.90f);
        art.setImageResource(artworkResource);
        art.setScaleType(ImageView.ScaleType.FIT_CENTER);
        tintArtwork(art,artworkResource);
        LinearLayout.LayoutParams artSpace = grid ? new LinearLayout.LayoutParams(-1,0,1)
                : new LinearLayout.LayoutParams(0,-1);
        content.addView(art,artSpace);
        if (entry != null) showCover(source,entry,art,false);
        LinearLayout info = new LinearLayout(this);
        info.setOrientation(LinearLayout.VERTICAL);
        if (grid) {
            divider(content);
            info.setPadding(dp(6),dp(5),dp(6),dp(6));
            info.setMinimumHeight(dp(30));
        }
        content.addView(info,grid ? new LinearLayout.LayoutParams(-1,-2) : new LinearLayout.LayoutParams(0,-2,1));
        TextView heading = label(title,grid ? 14 : 16);
        if (grid && !publication) heading.setGravity(android.view.Gravity.CENTER);
        heading.setMaxLines(grid ? 1 : 2);
        heading.setEllipsize(android.text.TextUtils.TruncateAt.END);
        info.addView(heading);
        if (entry != null) {
            String authors = String.join(", ",displayAuthors(entry.authors,
                    source.optInt("authorOrder",data.getInt("catalogAuthorOrder",0))));
            if (!authors.isEmpty()) {
                TextView author = label(authors,grid ? 11 : 12);
                if (grid && !publication) author.setGravity(android.view.Gravity.CENTER);
                author.setSingleLine();
                author.setEllipsize(android.text.TextUtils.TruncateAt.END);
                info.addView(author);
            }
            String excerpt = entry.description.isEmpty() ? entry.summary : entry.description;
            if (!excerpt.isEmpty() && !grid) {
                TextView summary = label(plainText(excerpt),12);
                summary.setMaxLines(2);
                summary.setEllipsize(android.text.TextUtils.TruncateAt.END);
                info.addView(summary);
            }
        }
        placePagedItem(item);
    }

    private Opds.Link catalogSearchLink(Opds.Feed latest,Opds.Feed first) {
        Opds.Link fallback = null;
        for (Opds.Feed feed : new Opds.Feed[]{latest,first}) {
            for (Opds.Link link : feed.links) {
                if (!"search".equals(link.rel)) continue;
                if (hasSearchTerms(link.url)) return link;
                if (fallback == null) fallback = link;
            }
        }
        return fallback;
    }

    private static boolean hasSearchTerms(String template) {
        return template.contains("{searchTerms}") || template.contains("{searchTerms?}")
                || template.contains("%7BsearchTerms%7D") || template.contains("%7BsearchTerms?%7D");
    }

    private String searchUrl(JSONObject source, Opds.Link link, String query, Opds.Request request) throws Exception {
        String template = link.url;
        if (!hasSearchTerms(template) && link.type.contains("opensearchdescription")) {
            Response connection = Opds.connect(link.url,Opds.address(source.optString("url")),
                    catalogUser(source),catalogPassword(source),request,
                    isLocalCatalog(source),false,Opds.XML_TIMEOUT_MS);
            try (InputStream input = Opds.response(connection,Opds.MAX_XML_BYTES,Opds.XML_TIMEOUT_MS)) {
                org.xmlpull.v1.XmlPullParser xml = android.util.Xml.newPullParser();
                xml.setFeature(org.xmlpull.v1.XmlPullParser.FEATURE_PROCESS_NAMESPACES,true);
                xml.setInput(input,null);
                while (xml.next() != org.xmlpull.v1.XmlPullParser.END_DOCUMENT)
                    if (xml.getEventType() == org.xmlpull.v1.XmlPullParser.START_TAG && "Url".equals(xml.getName())) {
                        String candidate = xml.getAttributeValue(null,"template");
                        if (candidate != null && candidate.contains("{searchTerms")) {
                            String pageOffset = xml.getAttributeValue(null,"pageOffset");
                            if (pageOffset == null || !pageOffset.matches("[0-9]+")) pageOffset = "1";
                            return Opds.resolve(Opds.address(connection.request().url().toString()),
                                    expand(candidate,query,pageOffset)).toString();
                        }
                    }
                throw new Opds.RequestException(R.string.error_search_template);
            } finally { connection.close(); }
        }
        return expand(template,query,"1");
    }

    private static String expand(String template, String query, String startPage) throws Exception {
        String encoded = URLEncoder.encode(query,"UTF-8").replace("+","%20");
        return template.replace("{startPage}",startPage).replace("{startPage?}",startPage)
                .replace("%7BstartPage%7D",startPage).replace("%7BstartPage?%7D",startPage)
                .replace("%7BstartPage%3F%7D",startPage)
                .replace("{searchTerms}",encoded).replace("{searchTerms?}",encoded)
                .replace("%7BsearchTerms%7D",encoded).replace("%7BsearchTerms?%7D",encoded);
    }

    private String catalogLoadError(Exception error) {
        String heading = localizedString(R.string.error_page);
        return heading + "\n" + catalogErrorDetail(error);
    }

    private String catalogErrorDetail(Exception error) {
        if (error instanceof Opds.RequestException) {
            Opds.RequestException failure = (Opds.RequestException)error;
            return localizedString(failure.resource,failure.args);
        }
        if (error instanceof java.net.SocketTimeoutException) return localizedString(R.string.error_timeout);
        if (error instanceof java.net.UnknownHostException) return localizedString(R.string.error_dns);
        if (error instanceof javax.net.ssl.SSLException) return localizedString(R.string.error_tls);
        if (error instanceof java.net.ConnectException) return localizedString(R.string.error_connection);
        String detail = error.getMessage();
        if (error instanceof java.io.EOFException
                || (detail != null && detail.startsWith("unexpected end of stream"))) {
            return localizedString(R.string.error_stream);
        }
        if (error instanceof org.xmlpull.v1.XmlPullParserException) return localizedString(R.string.error_xml);
        if (error instanceof IllegalArgumentException) return localizedString(R.string.error_request_address);
        if (error instanceof java.io.IOException) return localizedString(R.string.error_network);
        return localizedString(R.string.error_unknown);
    }

    private void showCatalogLoadError(CatalogPages pages, Exception error) {
        pages.loadError = catalogLoadError(error);
        pages.errorNotice.setText(pages.loadError);
        pages.errorNotice.setVisibility(View.VISIBLE);
    }

    private void failure(int ticket, Exception error, TextView subtitle) {
        runOnUiThread(() -> {
            if (generation == ticket && !isDestroyed()) {
                stopLoadingDots();
                ((View)subtitle.getParent()).setVisibility(View.GONE);
                body.removeAllViews();
                TextView notice = literalLabel(catalogLoadError(error),16);
                notice.setPadding(dp(10),dp(5),dp(10),dp(5));
                body.addView(notice);
            }
        });
    }

    private void catalogToolbar(JSONObject source,CatalogPages pages,Opds.Link searchTemplate,
                                String query,Runnable restore,Runnable refresh) {
        ImageButton refreshIcon = iconButton(R.drawable.blank_catalog_md,"Refresh the catalog page",
                refresh);
        addToolbarIcon(refreshIcon,1);
        renderCatalogIcon(refreshIcon,source,source.optBoolean("defaultIcon"));
        Opds.Link search = searchTemplate != null ? searchTemplate : catalogSearchLink(pages.latest,pages.first);
        if (search != null) {
            Opds.Link catalogSearch = search;
            Runnable editSearch = () -> searchForm(query.isEmpty() ? data.getString("lastCatalogSearch","") : query,
                    true,false,false,!query.isEmpty(),restore,(newQuery,byMetadata,currentFolder) -> 
                searchCatalog(source,catalogSearch,newQuery));
            if (query.isEmpty()) action("Search",editSearch);
            else addToolbarIcon(iconButton(R.drawable.button_edit,"Edit search",editSearch));
        }
        addCatalogSettings(restore);
    }

    private void addCatalogSettings(Runnable restore) {
        action("Settings",() -> {
            back.push(restore);
            openSettings(2);
        });
    }

    private void searchCatalog(JSONObject source,Opds.Link catalogSearch,String newQuery) {
        screen("Search",true);
        addCatalogSettings(() -> searchCatalog(source,catalogSearch,newQuery));
        TextView status = addSubtitle(local("Search"));
        animateLoadingHeading(status,"Search");
        int ticket = generation;
        loadCatalog(() -> {},request -> {
            try {
                String target = searchUrl(source,catalogSearch,newQuery,request);
                completeCatalogLoad(request,() -> {
                    if (!isDestroyed() && !isFinishing() && ticket == generation) {
                        feed(source,target,catalogSearch,newQuery);
                    }
                });
            } catch (Exception e) {
                completeCatalogLoad(request,() -> {
                    if (ticket != generation) return;
                    failure(ticket,e,status);
                });
            }
        });
    }

    private void book(JSONObject source,Opds.Entry entry,CatalogPages catalog,Opds.Link searchTemplate,
                      String query,String pageUrl,int[] selectedFormat,int[] currentPage) {
        String defaultFormat = data.getString("format","FB2");
        Runnable restore = () -> {
            if (!defaultFormat.equals(data.getString("format","FB2"))) selectedFormat[0] = -1;
            book(source,entry,catalog,searchTemplate,query,pageUrl,selectedFormat,currentPage);
        };
        screenWithDisplayTitle(source.optString("name"),true);
        TextView subtitle = addSubtitle(local("About the book"));
        catalogToolbar(source,catalog,searchTemplate,query,restore,() -> {
            cancelCatalogLoad();
            animateLoadingHeading(subtitle);
            int ticket = generation;
            loadCatalog(() -> {},request -> {
                try {
                    Opds.Feed updated = Opds.load(pageUrl,Opds.address(source.optString("url")),
                            catalogUser(source),catalogPassword(source),request,
                            isLocalCatalog(source),!query.isEmpty(),Opds.MAX_XML_BYTES);
                    Opds.Entry refreshed = updated.entries.stream()
                            .filter(candidate -> samePublication(entry,candidate))
                            .findFirst().orElse(null);
                    completeCatalogLoad(request,() -> {
                        if (ticket != generation || isDestroyed()) return;
                        if (refreshed != null) {
                            book(source,refreshed,catalog,searchTemplate,query,pageUrl,selectedFormat,currentPage);
                        } else {
                            stopLoadingDots();
                            subtitle.setText(local("About the book"));
                            toastError(R.string.error_page);
                        }
                    });
                } catch (Exception error) {
                    completeCatalogLoad(request,() -> {
                        if (ticket != generation || isDestroyed()) return;
                        stopLoadingDots();
                        subtitle.setText(local("About the book"));
                        Toast.makeText(this,catalogLoadError(error),Toast.LENGTH_LONG).show();
                    });
                }
            });
        });
        footer.removeAllViews();
        footer.setVisibility(View.VISIBLE);
        footerDivider.setVisibility(View.VISIBLE);
        ScrollView bookScroll = scroll;
        fixedPages = true;
        bookScroll.setVerticalScrollBarEnabled(false);
        body.setPadding(dp(10),dp(10),dp(10),dp(10));
        LinearLayout metadataLine = new LinearLayout(this);
        metadataLine.setGravity(android.view.Gravity.TOP);
        LinearLayout.LayoutParams contentSpace = new LinearLayout.LayoutParams(-1,-2);
        body.addView(metadataLine,contentSpace);
        ImageView cover = publicationArtwork(R.drawable.blank_book_lg_artwork);
        int initialCoverWidth = bookCoverWidth();
        metadataLine.addView(cover,new LinearLayout.LayoutParams(initialCoverWidth,
                Math.round(initialCoverWidth * 1.5f)));
        showCover(source,entry,cover,true);

        LinearLayout facts = new LinearLayout(this);
        facts.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams factsSpace = new LinearLayout.LayoutParams(0,-2,1);
        factsSpace.leftMargin = dp(10);
        metadataLine.addView(facts,factsSpace);
        String bookTitle = entry.title.isEmpty() ? local("Untitled") : entry.title;
        TextView titleFact = addBookFact(facts,bookTitle,16);
        List<String> authors = displayAuthors(entry.authors,source.optInt("authorOrder",data.getInt("catalogAuthorOrder",0)));
        int authorSize = 12;
        String authorText = String.join(", ",authors);
        TextView authorFact = authors.isEmpty() ? null : addBookFact(facts,authorText,authorSize);
        addBookFormats(facts,source,entry,selectedFormat);
        LinearLayout pageArea = new LinearLayout(this);
        pageArea.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams pageSpace = new LinearLayout.LayoutParams(-1,-2);
        int annotationGap = dp(10);
        pageSpace.topMargin = annotationGap;
        body.addView(pageArea,pageSpace);
        List<CharSequence> descriptions = new ArrayList<>();
        for (CharSequence description : new CharSequence[]{
                entry.summaryIsText ? entry.summary : android.text.Html.fromHtml(entry.summary,0),
                entry.descriptionIsText ? entry.description : android.text.Html.fromHtml(entry.description,0)}) {
            int start = 0, end = description.length();
            while (start < end && Character.isWhitespace(description.charAt(start))) start++;
            while (end > start && Character.isWhitespace(description.charAt(end-1))) end--;
            if (start < end) descriptions.add(description.subSequence(start,end));
        }
        if (descriptions.size() == 2) {
            String summary = descriptions.get(0).toString();
            String content = descriptions.get(1).toString();
            String summaryWithoutEllipsis = summary.replaceFirst("[\\s\\p{Z}]*(?:\\.{3}|\u2026)$","");
            if (summary.equals(content) || summaryWithoutEllipsis.equals(content)) {
                descriptions.remove(0);
            }
        }
        android.text.SpannableString categories = new android.text.SpannableString(String.join(", ",entry.categories));
        if (categories.length() > 0) {
            categories.setSpan(new android.text.style.StyleSpan(android.graphics.Typeface.ITALIC),
                    0,categories.length(),android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        List<View> links = new ArrayList<>();
        for (Opds.Link link : entry.links) {
            if (link.acquisition() || !(link.feed() || link.externalPage())) continue;
            String name = link.title.isEmpty() ? (link.feed() ? "Related catalog" : "Open web page") : link.title;
            Runnable open = link.feed() ? () -> {
                back.push(restore);
                feed(source,link.url);
            } : () -> open(Uri.parse(link.url),null);
            TextView title = new BookLinkView();
            title.setText(name);
            setScaledTextSize(title,14);
            title.setTextColor(ink);
            title.setFocusable(true);
            title.setOnClickListener(view -> open.run());
            title.setGravity(android.view.Gravity.CENTER_VERTICAL);
            title.setLayoutParams(new LinearLayout.LayoutParams(-1,-2));
            links.add(title);
        }
        List<List<View>> pages = new ArrayList<>();
        TextView indicator = label("",14);
        indicator.setGravity(android.view.Gravity.CENTER);
        Runnable render = () -> {
            metadataLine.setVisibility(currentPage[0] == 0 ? View.VISIBLE : View.GONE);
            pageSpace.topMargin = currentPage[0] == 0 ? annotationGap : 0;
            pageArea.setLayoutParams(pageSpace);
            pageArea.removeAllViews();
            bookScroll.scrollTo(0,0);
            for (View item : pages.get(currentPage[0])) pageArea.addView(item);
            indicator.setText((currentPage[0]+1)+"/"+pages.size());
        };
        flipPage = direction -> {
            if (pages.size() <= 1) return;
            closeCoverPreview();
            currentPage[0] = Math.floorMod(currentPage[0]+direction,pages.size());
            render.run();
        };
        ImageButton previous = iconButton(R.drawable.page_previous,"Previous page",() -> flipPage.accept(-1));
        ImageButton next = iconButton(R.drawable.page_next,"Next page",() -> flipPage.accept(1));
        addPageControls(footer,previous,indicator,next);
        for (int i = 0; i < footer.getChildCount(); i++) footer.getChildAt(i).setVisibility(View.INVISIBLE);
        LinearLayout bookFooter = footer;
        int[] lastSize = {-1,-1,-1,-1};
        bookScroll.getViewTreeObserver().addOnPreDrawListener(() -> {
            if (scroll != bookScroll) return true;
            int availableWidth = bookScroll.getWidth()-body.getPaddingLeft()-body.getPaddingRight();
            int availableHeight = bookScroll.getHeight()-body.getPaddingTop()-body.getPaddingBottom();
            if (availableWidth <= 0 || availableHeight <= 0) return true;
            int coverWidth = bookCoverWidth();
            int coverHeight = Math.min(availableHeight,Math.round(coverWidth * 1.5f));
            android.view.ViewGroup.LayoutParams coverSpace = cover.getLayoutParams();
            if (coverSpace.width != coverWidth || coverSpace.height != coverHeight) {
                coverSpace.width = coverWidth;
                coverSpace.height = coverHeight;
                cover.setLayoutParams(coverSpace);
                return false;
            }
            int widthSpec = View.MeasureSpec.makeMeasureSpec(availableWidth,View.MeasureSpec.EXACTLY);
            int heightSpec = View.MeasureSpec.makeMeasureSpec(0,View.MeasureSpec.UNSPECIFIED);
            metadataLine.measure(widthSpec,heightSpec);
            int factsWidthSpec = View.MeasureSpec.makeMeasureSpec(facts.getMeasuredWidth(),View.MeasureSpec.EXACTLY);
            int titleHeight = bookFactHeight(titleFact,factsWidthSpec,heightSpec);
            int authorHeight = bookFactHeight(authorFact,factsWidthSpec,heightSpec);
            int remainingFactsHeight = facts.getMeasuredHeight() - titleHeight - authorHeight;
            if (titleFact.getVisibility() == View.GONE) remainingFactsHeight += titleHeight;
            if (authorFact != null && authorFact.getVisibility() == View.GONE) remainingFactsHeight += authorHeight;
            boolean authorOverflow = authorFact != null && remainingFactsHeight+authorHeight > availableHeight;
            boolean titleOverflow = authorOverflow || remainingFactsHeight+titleHeight+authorHeight > availableHeight;
            int titleVisibility = titleOverflow ? View.GONE : View.VISIBLE;
            int authorVisibility = authorOverflow ? View.GONE : View.VISIBLE;
            boolean factsChanged = titleFact.getVisibility() != titleVisibility
                    || authorFact != null && authorFact.getVisibility() != authorVisibility;
            if (factsChanged) {
                titleFact.setVisibility(titleVisibility);
                if (authorFact != null) authorFact.setVisibility(authorVisibility);
                metadataLine.measure(widthSpec,heightSpec);
            }
            int metadataHeight = metadataLine.getMeasuredHeight();
            int titleState = authorOverflow ? 2 : titleOverflow ? 1 : 0;
            if (lastSize[0] == availableWidth && lastSize[1] == availableHeight
                    && lastSize[2] == metadataHeight && lastSize[3] == titleState) return true;
            lastSize[0] = availableWidth;
            lastSize[1] = availableHeight;
            lastSize[2] = metadataHeight;
            lastSize[3] = titleState;
            pageArea.removeAllViews();
            pages.clear();
            List<View> page = new ArrayList<>();
            pages.add(page);
            int used = 0;
            int capacity = Math.max(0,availableHeight-metadataHeight-annotationGap);
            List<CharSequence> textBlocks = new ArrayList<>(descriptions);
            if (authorOverflow) textBlocks.add(0,authorText);
            if (titleOverflow) textBlocks.add(0,bookTitle);
            if (categories.length() > 0) textBlocks.add(categories);
            for (int block = 0; block < textBlocks.size(); block++) {
                CharSequence description = textBlocks.get(block);
                boolean afterAnnotation = description == categories && !descriptions.isEmpty();
                boolean titleBlock = titleOverflow && block == 0;
                int textSize = titleBlock ? 16 : authorSize;
                TextView measureText = label("",textSize);
                android.text.StaticLayout layout = android.text.StaticLayout.Builder
                        .obtain(description,0,description.length(),measureText.getPaint(),availableWidth)
                        .setIncludePad(false)
                        .setBreakStrategy(android.text.Layout.BREAK_STRATEGY_SIMPLE)
                        .build();
                int line = 0;
                int gapBeforeBlock = afterAnnotation && used > 0 ? dp(10) : 0;
                if (layout.getHeight() > capacity-used-gapBeforeBlock
                        && (pages.size() == 1 ? titleBlock : layout.getHeight() <= availableHeight)) {
                    page = new ArrayList<>();
                    pages.add(page);
                    capacity = availableHeight;
                    used = 0;
                }
                while (line < layout.getLineCount()) {
                    int gap = line == 0 && used > 0 ? gapBeforeBlock : 0;
                    int startTop = layout.getLineTop(line);
                    int end = line;
                    while (end < layout.getLineCount()
                            && used+gap+layout.getLineBottom(end)-startTop <= capacity) end++;
                    if (end == line && (pages.size() == 1 || used > 0)) {
                        page = new ArrayList<>();
                        pages.add(page);
                        capacity = availableHeight;
                        used = 0;
                        continue;
                    }
                    if (end == line) end++;
                    TextView text = label("",textSize);
                    text.setIncludeFontPadding(false);
                    text.setBreakStrategy(android.text.Layout.BREAK_STRATEGY_SIMPLE);
                    int endOffset = layout.getLineEnd(end-1);
                    if (endOffset > layout.getLineStart(line) && description.charAt(endOffset-1) == '\n') endOffset--;
                    text.setText(description.subSequence(layout.getLineStart(line),endOffset));
                    LinearLayout.LayoutParams textSpace = new LinearLayout.LayoutParams(-1,-2);
                    textSpace.topMargin = gap;
                    text.setLayoutParams(textSpace);
                    page.add(text);
                    used += gap+layout.getLineBottom(end-1)-startTop;
                    line = end;
                }
            }
            for (View link : links) {
                link.measure(widthSpec,heightSpec);
                int height = link.getMeasuredHeight();
                int gap = used > 0 ? dp(10) : 0;
                if (used+gap+height > capacity && (pages.size() == 1 || used > 0)) {
                    page = new ArrayList<>();
                    pages.add(page);
                    capacity = availableHeight;
                    used = 0;
                    gap = 0;
                }
                LinearLayout.LayoutParams space = (LinearLayout.LayoutParams) link.getLayoutParams();
                space.topMargin = gap;
                page.add(link);
                used += gap+height;
            }
            currentPage[0] = Math.min(currentPage[0],pages.size()-1);
            for (int i = 0; i < bookFooter.getChildCount(); i++)
                bookFooter.getChildAt(i).setVisibility(pages.size() > 1 ? View.VISIBLE : View.INVISIBLE);
            render.run();
            return false;
        });
    }

    private final class BookLinkView extends TextView {
        private final android.graphics.Paint underline = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);

        BookLinkView() {
            super(ShelfActivity.this);
            underline.setStrokeWidth(dp(1));
        }

        @Override protected void drawableStateChanged() {
            super.drawableStateChanged();
            invalidate();
        }

        @Override protected void onDraw(android.graphics.Canvas canvas) {
            super.onDraw(canvas);
            android.text.Layout layout = getLayout();
            if (layout == null) return;
            underline.setColor(isPressed() ? PRESSED_LINK_COLOR : getCurrentTextColor());
            int left = getCompoundPaddingLeft();
            int baseline = getBaseline() - layout.getLineBaseline(0);
            for (int line = 0; line < layout.getLineCount(); line++) {
                float y = baseline + layout.getLineBaseline(line) + dp(1);
                canvas.drawLine(left + layout.getLineLeft(line),y,left + layout.getLineRight(line),y,underline);
            }
        }
    }

    private int bookCoverWidth() {
        android.util.DisplayMetrics metrics = getResources().getDisplayMetrics();
        boolean landscape = getResources().getConfiguration().orientation
                == android.content.res.Configuration.ORIENTATION_LANDSCAPE;
        return Math.round((landscape ? scroll.getHeight() : metrics.widthPixels)*0.4f);
    }

    private boolean samePublication(Opds.Entry original,Opds.Entry candidate) {
        if (!original.id.isEmpty() && original.id.equals(candidate.id)) return true;
        return original.links.stream().filter(Opds.Link::acquisition)
                .anyMatch(link -> candidate.links.stream().anyMatch(other -> other.acquisition()
                        && link.url.equals(other.url)));
    }

    private TextView addBookFact(LinearLayout facts,String value,int size) {
        TextView line = literalLabel(value,size);
        LinearLayout.LayoutParams space = new LinearLayout.LayoutParams(-1,-2);
        if (facts.getChildCount() > 0) space.topMargin = dp(5);
        facts.addView(line,space);
        return line;
    }

    private int bookFactHeight(TextView fact,int widthSpec,int heightSpec) {
        if (fact == null) return 0;
        if (fact.getVisibility() == View.GONE) fact.measure(widthSpec,heightSpec);
        return fact.getMeasuredHeight() + ((LinearLayout.LayoutParams)fact.getLayoutParams()).topMargin;
    }

    private void addBookFormats(LinearLayout facts,JSONObject source,Opds.Entry entry,int[] selected) {
        java.util.Map<Integer,Opds.Link> formats = new java.util.LinkedHashMap<>();
        for (Opds.Link link : entry.links) {
            int index = format(link.url,link.type);
            if (link.acquisition() && index >= 0) formats.putIfAbsent(index,link);
        }
        if (formats.isEmpty()) return;
        if (!formats.containsKey(selected[0])) {
            selected[0] = formats.keySet().iterator().next();
            String preferred = data.getString("format","FB2");
            for (int index : formats.keySet()) {
                if (FORMATS[index].equalsIgnoreCase(preferred)) selected[0] = index;
            }
        }
        LinearLayout formatLine = new LinearLayout(this);
        formatLine.setGravity(android.view.Gravity.TOP);
        LinearLayout.LayoutParams formatSpace = new LinearLayout.LayoutParams(-1,-2);
        formatSpace.topMargin = dp(10);
        facts.addView(formatLine,formatSpace);
        java.util.Map<Integer,TextView> labels = new java.util.LinkedHashMap<>();
        LinearLayout options = new LinearLayout(this) {
            private int arrangedWidth = -1;

            @Override protected void onMeasure(int widthSpec,int heightSpec) {
                int available = View.MeasureSpec.getSize(widthSpec);
                if (available > 0 && available != arrangedWidth) {
                    arrangedWidth = available;
                    arrange(available);
                }
                super.onMeasure(widthSpec,heightSpec);
            }

            private void arrange(int available) {
                    removeAllViews();
                    int padding = dp(4);
                    int gap = dp(2);
                    LinearLayout line = new LinearLayout(ShelfActivity.this);
                    addView(line,new LinearLayout.LayoutParams(-1,-2));
                    int used = 0;
                    for (TextView button : labels.values()) {
                        button.setPadding(padding,0,padding,0);
                        int width = Math.min(available,(int)Math.ceil(button.getPaint().measureText(button.getText().toString()))
                                +button.getPaddingLeft()+button.getPaddingRight());
                        if (used > 0 && used+gap+width > available) {
                            line = new LinearLayout(ShelfActivity.this);
                            addView(line,new LinearLayout.LayoutParams(-1,-2));
                            used = 0;
                        }
                        if (button.getParent() instanceof LinearLayout) ((LinearLayout)button.getParent()).removeView(button);
                        LinearLayout.LayoutParams buttonSpace = new LinearLayout.LayoutParams(width,-2);
                        buttonSpace.setMarginStart(used > 0 ? gap : 0);
                        line.addView(button,buttonSpace);
                        used += width+buttonSpace.getMarginStart();
                    }
            }
        };
        options.setOrientation(LinearLayout.VERTICAL);
        formatLine.addView(options,new LinearLayout.LayoutParams(0,-2,1));
        ImageButton download = iconButton(R.drawable.button_download,"Download",
                () -> download(source,entry,formats.get(selected[0]),selected[0]));
        int downloadWidth = dp(36);
        int downloadHeight = textControlHeight(34,14);
        int downloadIconSize = dp(26);
        fitPanelIcon(download,downloadHeight,downloadIconSize,(downloadWidth-downloadIconSize)/2);
        formatLine.addView(download,new LinearLayout.LayoutParams(downloadWidth,downloadHeight));
        bookDownloadButton = download;
        Runnable update = () -> {
            for (java.util.Map.Entry<Integer,TextView> option : labels.entrySet()) {
                boolean active = option.getKey() == selected[0];
                TextView button = option.getValue();
                button.setSelected(active);
                button.setBackground(buttonFrame(active ? ink : Color.TRANSPARENT,false));
            }
            bookDownloadKey = downloadKey(source,formats.get(selected[0]).url);
            updateDownloadButton(bookDownloadKey);
        };
        for (int index : formats.keySet()) {
            TextView button = label(FORMATS[index].toLowerCase(Locale.ROOT),14);
            button.setGravity(android.view.Gravity.CENTER);
            button.setPadding(dp(4),0,dp(4),0);
            button.setMinimumHeight(textControlHeight(34,14));
            button.setFocusable(true);
            button.setOnClickListener(v -> {
                selected[0] = index;
                update.run();
            });
            labels.put(index,button);
        }
        update.run();
    }

    private void headerIcon(int resource) {
        ImageView icon = publicationArtwork(resource);
        addToolbarIcon(icon,1);
    }

    private ImageView publicationArtwork(int resource) {
        ImageView image = new ImageView(this);
        image.setImageResource(resource);
        image.setScaleType(ImageView.ScaleType.FIT_CENTER);
        tintArtwork(image,resource);
        return image;
    }

    private void tintArtwork(ImageView image,int resource) {
        if (ink != Color.WHITE) return;
        if (resource == R.drawable.blank_catalog_md
                || resource == R.drawable.blank_book_lg_artwork) {
            image.setColorFilter(new android.graphics.ColorMatrixColorFilter(new float[]{
                    -1,0,0,0,255, 0,-1,0,0,255, 0,0,-1,0,255, 0,0,0,1,0
            }));
        } else image.setColorFilter(ink);
    }

    private String plainText(String value) {
        return android.text.Html.fromHtml(value,0).toString().trim();
    }

    private void showCover(JSONObject source, Opds.Entry entry, ImageView imageView, boolean large) {
        Opds.Link best = null;
        for (Opds.Link candidate : entry.links) {
            if (candidate.rel.endsWith("/image") || candidate.rel.endsWith("/cover")) {
                if (best == null || large) best = candidate;
            }
            if (candidate.rel.contains("thumbnail") && (best == null || !large)) best = candidate;
        }
        if (best == null) return;
        loadArtwork(source,best.url,large,image -> setPublicationCover(imageView,image,large));
    }

    private void loadArtwork(JSONObject source,String link,boolean large,
                             java.util.function.Consumer<android.graphics.Bitmap> display) {
        loadArtwork(source,link,large,false,display);
    }

    private void loadArtwork(JSONObject source,String link,boolean large,boolean catalogIcon,
                             java.util.function.Consumer<android.graphics.Bitmap> display) {
        String cacheKey = artworkKey(source,link,large);
        int ticket = generation;
        android.graphics.Bitmap cached = covers.get(cacheKey);
        android.util.AtomicFile savedIcon = null;
        if (catalogIcon) {
            try {
                savedIcon = new android.util.AtomicFile(new java.io.File(catalogIconDirectory(),catalogIconName(cacheKey)));
                synchronized (CATALOG_ICON_CACHE_LOCK) {
                    if (cached == null && savedIcon.getBaseFile().isFile()) {
                        try (InputStream input = savedIcon.openRead()) {
                            cached = android.graphics.BitmapFactory.decodeStream(input);
                        }
                    }
                }
            } catch (Exception ignored) {}
        }
        if (cached != null) {
            if (savedIcon != null && !savedIcon.getBaseFile().isFile()) cacheCatalogIcon(savedIcon,cached);
            covers.put(cacheKey,cached);
            display.accept(cached);
            return;
        }
        android.util.AtomicFile destination = savedIcon;
        artwork.execute(() -> {
            if (generation != ticket || Thread.currentThread().isInterrupted()) return;
            Response connection = null;
            android.graphics.Bitmap loaded = null;
            try {
                connection = Opds.connect(link,Opds.address(source.optString("url")),
                        catalogUser(source),catalogPassword(source),null,
                        isLocalCatalog(source),false,Opds.XML_TIMEOUT_MS);
                byte[] bytes;
                try (InputStream input = Opds.response(connection,8L * 1024 * 1024,Opds.XML_TIMEOUT_MS)) {
                    java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream();
                    byte[] buffer = new byte[8192];
                    for (int count; (count = input.read(buffer)) != -1;) {
                        if (output.size() + count > 8 * 1024 * 1024) return;
                        output.write(buffer,0,count);
                    }
                    bytes = output.toByteArray();
                }
                if (bytes.length > 8 * 1024 * 1024) return;
                android.graphics.BitmapFactory.Options options = new android.graphics.BitmapFactory.Options();
                options.inJustDecodeBounds = true;
                android.graphics.BitmapFactory.decodeByteArray(bytes,0,bytes.length,options);
                options.inSampleSize = 1;
                int edge = large ? 900 : 220;
                while (Math.max(options.outWidth,options.outHeight)/options.inSampleSize > edge * 2)
                    options.inSampleSize *= 2;
                options.inJustDecodeBounds = false;
                android.graphics.Bitmap image = android.graphics.BitmapFactory.decodeByteArray(bytes,0,bytes.length,options);
                if (image == null) return;
                covers.put(cacheKey,image);
                if (destination != null) cacheCatalogIcon(destination,image);
                loaded = image;
            } catch (Exception ignored) {
                // A missing cover does not prevent opening the book.
            } finally {
                if (connection != null) connection.close();
                android.graphics.Bitmap result = loaded;
                if (result != null || catalogIcon)
                    runOnUiThread(() -> { if (!isDestroyed() && generation == ticket) display.accept(result); });
            }
        });
    }

    private java.io.File catalogIconDirectory() {
        return new java.io.File(getFilesDir(),"catalog-icons");
    }

    private static void renewCatalogCacheScope(JSONObject source) throws org.json.JSONException {
        source.put("cacheScope",java.util.UUID.randomUUID().toString());
        source.remove("feedIcon");
    }

    private static String artworkKey(JSONObject source,String link,boolean large) {
        return source.optString("cacheScope") + "|" + link + "|" + large;
    }

    private static String downloadKey(JSONObject source,String url) {
        return "download:" + source.optString("cacheScope") + "|" + url;
    }

    private static String catalogIconName(String cacheKey) throws java.security.NoSuchAlgorithmException {
        byte[] key = java.security.MessageDigest.getInstance("SHA-256")
                .digest(cacheKey.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return android.util.Base64.encodeToString(key,android.util.Base64.URL_SAFE | android.util.Base64.NO_WRAP)+".png";
    }

    private java.util.Set<String> savedCatalogIcons() throws org.json.JSONException,java.security.NoSuchAlgorithmException {
        java.util.Set<String> retained = new java.util.HashSet<>();
        JSONArray configured = new JSONArray(data.getString("sources","[]"));
        for (int i = 0; i < configured.length(); i++) {
            JSONObject source = configured.getJSONObject(i);
            String url = source.optString("url");
            String icon = source.optString("feedIcon");
            if (!url.isEmpty() && !icon.isEmpty() && source.has("cacheScope"))
                retained.add(catalogIconName(artworkKey(source,icon,false)));
        }
        return retained;
    }

    private void pruneCatalogIcons() {
        synchronized (CATALOG_ICON_CACHE_LOCK) {
            java.io.File directory = catalogIconDirectory();
            java.io.File[] files = directory.listFiles();
            if (files == null) return;
            try {
                java.util.Set<String> retained = savedCatalogIcons();
                for (java.io.File file : files) {
                    String name = file.getName();
                    if (!file.isFile() || !name.matches("[A-Za-z0-9_-]{43}=\\.png(?:\\.(?:new|bak))?")) continue;
                    String base = name.substring(0,48);
                    if (!retained.contains(base))
                        new android.util.AtomicFile(new java.io.File(directory,base)).delete();
                }
            } catch (org.json.JSONException | java.security.NoSuchAlgorithmException ignored) {
                // Leave cache files intact when the configured catalog list cannot be read.
            }
        }
    }

    private void cacheCatalogIcon(android.util.AtomicFile destination,android.graphics.Bitmap bitmap) {
        synchronized (CATALOG_ICON_CACHE_LOCK) {
            if (destination.getBaseFile().isFile()) return;
            java.io.FileOutputStream output = null;
            try {
                if (!savedCatalogIcons().contains(destination.getBaseFile().getName())) return;
                output = destination.startWrite();
                if (!bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,output)) throw new java.io.IOException();
                destination.finishWrite(output);
            } catch (java.io.IOException | org.json.JSONException | java.security.NoSuchAlgorithmException ignored) {
                if (output != null) destination.failWrite(output);
            }
        }
    }

    private void setPublicationCover(ImageView image, android.graphics.Bitmap bitmap, boolean large) {
        if (image instanceof PlaceholderArtwork) ((PlaceholderArtwork)image).placeholder = false;
        image.clearColorFilter();
        image.setImageBitmap(bitmap);
        image.setScaleType(ImageView.ScaleType.FIT_CENTER);
        image.setContentDescription("Book cover");
        if (data.getBoolean("coverBorders",false)) {
            android.graphics.drawable.GradientDrawable border = new android.graphics.drawable.GradientDrawable();
            border.setStroke(dp(1),accent);
            image.setBackground(border);
        }
        if (large) image.setOnClickListener(v -> openCoverPreview(bitmap));
    }

    private void openCoverPreview(android.graphics.Bitmap bitmap) {
        if (coverPreview != null) return;
        ImageView preview = new ImageView(this);
        preview.setBackgroundColor(panel);
        preview.setScaleType(ImageView.ScaleType.FIT_CENTER);
        preview.setImageBitmap(bitmap);
        preview.setContentDescription(local("Close"));
        preview.setOnClickListener(view -> closeCoverPreview());

        scroll.setVisibility(View.INVISIBLE);
        pageFrame.addView(preview,new android.widget.FrameLayout.LayoutParams(-1,-1));
        coverPreview = preview;
    }

    private void closeCoverPreview() {
        if (coverPreview == null) return;
        pageFrame.removeView(coverPreview);
        coverPreview = null;
        scroll.setVisibility(View.VISIBLE);
    }

    static int format(String name, String mime) {
        String value = name.toLowerCase(Locale.ROOT).split("[?#]",2)[0];
        String type = (mime == null ? "" : mime).toLowerCase(Locale.ROOT).split(";",2)[0].trim();
        for (int i = 0; i < FORMATS.length; i++) {
            String ext = FORMATS[i].toLowerCase(Locale.ROOT);
            if (value.endsWith("."+ext) || value.endsWith("."+ext+".zip")) return i;
        }
        if (value.endsWith(".htm") || value.endsWith(".htm.zip")) return 7;
        for (int i = 0; i < FORMATS.length; i++) {
            String ext = FORMATS[i].toLowerCase(Locale.ROOT);
            if (type.equals(MIMES[i]) || type.equals("application/"+ext)
                    || type.equals("application/"+ext+"+zip")) return i;
        }
        if (type.equals("text/fb2+xml")) return 0;
        if (type.equals("text/rtf")) return 5;
        if (type.equals("image/djvu") || type.equals("image/x-djvu") || type.equals("image/vnd.djvu")) return 8;
        if (type.equals("audio/mp3")) return 9;
        if (type.equals("application/vnd.comicbook+zip")) return 10;
        if (type.equals("application/vnd.comicbook-rar")) return 11;
        return -1;
    }

    private void updateDownloadButton(String key) {
        if (bookDownloadButton == null || !key.equals(bookDownloadKey)) return;
        Integer percent = activeDownloads.get(key);
        boolean saved = !data.getString(key,"").isEmpty();
        boolean failed = failedDownloads.contains(key);
        if (percent != null) {
            android.graphics.drawable.Drawable current = bookDownloadButton.getDrawable();
            if (!(current instanceof DownloadIndicator) || !key.equals(((DownloadIndicator) current).key)) {
                bookDownloadButton.setImageDrawable(new DownloadIndicator(key));
            }
        } else {
            bookDownloadButton.setImageResource(saved ? R.drawable.button_success
                    : failed ? R.drawable.button_download_error : R.drawable.button_download);
        }
        bookDownloadButton.setContentDescription(percent != null
                ? local("Downloading book")+(percent >= 0 ? " "+percent+"%" : "")
                : local(saved ? "Open book" : failed ? "Retry download" : "Download"));
    }

    private final class DownloadIndicator extends android.graphics.drawable.Drawable {
        private static final int SPOKES = 8;
        private final String key;
        private final int frameDuration;
        private final long started = android.os.SystemClock.uptimeMillis();
        private final Runnable redraw = this::invalidateSelf;
        private final android.graphics.Paint paint = new android.graphics.Paint();

        DownloadIndicator(String key) {
            this.key = key;
            android.graphics.drawable.AnimationDrawable refresh =
                    (android.graphics.drawable.AnimationDrawable) getDrawable(R.drawable.memory_card_rescan);
            frameDuration = refresh.getDuration(0);
        }

        @Override public int getIntrinsicWidth() { return dp(48); }
        @Override public int getIntrinsicHeight() { return dp(48); }
        @Override public void setAlpha(int alpha) {}
        @Override public void setColorFilter(android.graphics.ColorFilter filter) {}
        @Override public int getOpacity() { return android.graphics.PixelFormat.TRANSLUCENT; }

        @Override public void draw(android.graphics.Canvas canvas) {
            android.graphics.Rect area = getBounds();
            float x = area.exactCenterX(), y = area.exactCenterY();
            float unit = Math.min(area.width(),area.height())/24f;
            long elapsed = android.os.SystemClock.uptimeMillis()-started;
            long frame = elapsed/frameDuration;
            int missing = (int)(frame%SPOKES);
            float radius = 10.55f*unit;
            paint.setStyle(android.graphics.Paint.Style.STROKE);
            paint.setColor(ink);
            paint.setStrokeWidth(.65f*unit);
            canvas.drawCircle(x,y,radius,paint);
            Integer percent = activeDownloads.get(key);
            if (percent != null && percent > 0) {
                paint.setStrokeWidth(1.45f*unit);
                canvas.drawArc(x-radius,y-radius,x+radius,y+radius,-90,percent*3.6f,false,paint);
            }

            paint.setStrokeWidth(unit);
            canvas.save();
            canvas.rotate(-90,x,y);
            for (int spoke = 0; spoke < SPOKES; spoke++) {
                if (spoke != missing) canvas.drawLine(x+3.4f*unit,y,x+6.1f*unit,y,paint);
                canvas.rotate(360f/SPOKES,x,y);
            }
            canvas.restore();

            unscheduleSelf(redraw);
            if (percent != null && isVisible()) scheduleSelf(redraw,started+(frame+1)*frameDuration);
        }
    }

    private void download(JSONObject source, Opds.Entry entry, Opds.Link link, int format) {
        String key = downloadKey(source,link.url);
        if (activeDownloads.containsKey(key)) return;
        String existing = data.getString(key,"");
        if (!existing.isEmpty()) {
            Uri uri = Uri.parse(existing);
            try (android.os.ParcelFileDescriptor file = getContentResolver().openFileDescriptor(uri,"r")) {
                if (file != null) { open(uri,MIMES[format]); return; }
            } catch (Exception ignored) {}
            data.edit().remove(key).apply();
        }
        activeDownloads.put(key,-1);
        failedDownloads.remove(key);
        updateDownloadButton(key);
        ImageButton downloadControl = bookDownloadButton;
        String extension = FORMATS[format].toLowerCase(Locale.ROOT);
        boolean normalize = extension.equals("pdf") || extension.equals("epub");
        String path = Uri.parse(link.url).getPath();
        boolean zipped = !normalize && ((path != null && path.toLowerCase(Locale.ROOT).endsWith(".zip"))
                || link.type.toLowerCase(Locale.ROOT).split(";",2)[0].trim().endsWith("+zip")
                && !extension.equals("cbz"));
        String fileName = safeName(entry.title)+"."+extension+(zipped ? ".zip" : "");
        String storageType = zipped ? "application/zip" : MIMES[format];
        String tree = data.getString("mainLibrary","");
        String authorFolder = "";
        for (JSONObject library : sources) {
            if (!library.has("tree") || !tree.equals(library.optString("tree"))) continue;
            if (library.optBoolean("authorFolders",true) && !entry.authors.isEmpty()) {
                int sourceOrder = source.optInt("authorOrder",data.getInt("catalogAuthorOrder",0));
                int folderOrder = library.optInt("folderAuthorOrder",1);
                List<String> authors = new ArrayList<>();
                for (String name : entry.authors) {
                    if (sourceOrder != 0 && folderOrder != 0 && sourceOrder != folderOrder) {
                        name = android.text.Html.fromHtml(name,0).toString().replaceAll("[\\s\\p{Z}]+"," ").trim();
                        int split = sourceOrder == 1 ? name.indexOf(' ') : name.lastIndexOf(' ');
                        if (split > 0) name = name.substring(split+1)+" "+name.substring(0,split);
                    }
                    if (!name.trim().isEmpty()) authors.add(name);
                }
                if (!authors.isEmpty()) authorFolder = safeName(String.join(", ",authors));
            }
            break;
        }
        String downloadFolder = authorFolder;
        worker.execute(() -> {
            Uri destination = null;
            String destinationParent = null;
            boolean shared = false;
            Response connection = null;
            java.io.File staging = null;
            try {
                String saved = data.getString(key,"");
                if (!saved.isEmpty()) {
                    try (android.os.ParcelFileDescriptor file = getContentResolver().openFileDescriptor(Uri.parse(saved),"r")) {
                        if (file != null) {
                            runOnUiThread(() -> {
                                finishDownload(key,true);
                                if (downloadControl == bookDownloadButton && key.equals(bookDownloadKey))
                                    open(Uri.parse(saved),MIMES[format]);
                            });
                            return;
                        }
                    } catch (Exception ignored) {}
                }
                connection = Opds.connect(link.url,Opds.address(source.optString("url")),
                        catalogUser(source),catalogPassword(source),null,
                        isLocalCatalog(source),false,Opds.DOWNLOAD_TIMEOUT_MS);
                if (!tree.isEmpty()) {
                    Uri root = Uri.parse(tree);
                    String rootId = DocumentsContract.getTreeDocumentId(root);
                    Uri folder = DocumentsContract.buildDocumentUriUsingTree(root,rootId);
                    if (!downloadFolder.isEmpty()) {
                        Uri author = null;
                        for (FileEntry candidate : children(root,rootId)) {
                            if (candidate.folder() && downloadFolder.equals(candidate.name)) {
                                author = DocumentsContract.buildDocumentUriUsingTree(root,candidate.id);
                                break;
                            }
                        }
                        if (author == null) author = DocumentsContract.createDocument(getContentResolver(),
                                folder,DocumentsContract.Document.MIME_TYPE_DIR,downloadFolder);
                        if (author == null) throw new java.io.IOException("Author folder unavailable");
                        folder = author;
                    }
                    destinationParent = DocumentsContract.getDocumentId(folder);
                    destination = DocumentsContract.createDocument(getContentResolver(),folder,storageType,fileName);
                } else {
                    ContentValues values = new ContentValues();
                    values.put(MediaStore.Downloads.DISPLAY_NAME,fileName);
                    values.put(MediaStore.Downloads.MIME_TYPE,storageType);
                    values.put(MediaStore.Downloads.RELATIVE_PATH,"Download/");
                    values.put(MediaStore.Downloads.IS_PENDING,1);
                    destination = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI,values);
                    shared = true;
                }
                if (destination == null) throw new java.io.IOException("No destination");
                if (normalize) staging = java.io.File.createTempFile("opds-download-", ".part",getCacheDir());
                long length = connection.body().contentLength();
                try (InputStream in = Opds.response(connection,BookArchive.MAX_BOOK_BYTES,Opds.DOWNLOAD_TIMEOUT_MS);
                     android.os.ParcelFileDescriptor file = staging == null
                             ? getContentResolver().openFileDescriptor(destination,"w")
                             : android.os.ParcelFileDescriptor.open(staging,android.os.ParcelFileDescriptor.MODE_WRITE_ONLY);
                     OutputStream out = checkedBookOutput(file,length)) {
                    byte[] buffer = new byte[32768];
                    long total = 0;
                    int lastPercent = -1;
                    for (int n; (n = in.read(buffer)) != -1;) {
                        out.write(buffer,0,n);
                        total += n;
                        if (length > 0) {
                            int percent = (int)Math.min(100,total*100/length);
                            if (percent != lastPercent) {
                                lastPercent = percent;
                                runOnUiThread(() -> {
                                    activeDownloads.put(key,percent);
                                    updateDownloadButton(key);
                                });
                            }
                        }
                    }
                    if (length > 0 && total != length) throw new java.io.IOException("Incomplete download");
                }
                if (staging != null) {
                    try (android.os.ParcelFileDescriptor file = getContentResolver().openFileDescriptor(destination,"w");
                         OutputStream out = checkedBookOutput(file,-1)) {
                        BookArchive.export(staging,extension,out,file.getFileDescriptor());
                    }
                }
                if (shared) {
                    ContentValues values = new ContentValues();
                    values.put(MediaStore.Downloads.IS_PENDING,0);
                    getContentResolver().update(destination,values,null,null);
                }
                synchronized (downloadRecordsLock) {
                    data.edit().putString(key,destination.toString()).apply();
                }
                if (!tree.isEmpty()) indexDownloadedBook(Uri.parse(tree),destination,destinationParent);
                runOnUiThread(() -> {
                    if (!tree.isEmpty()) clearFolderCounts(Uri.parse(tree));
                    finishDownload(key,true);
                    toast("Book saved");
                });
            } catch (Exception e) {
                if (destination != null) try {
                    if (shared) getContentResolver().delete(destination,null,null);
                    else DocumentsContract.deleteDocument(getContentResolver(),destination);
                } catch (Exception ignored) {}
                runOnUiThread(() -> {
                    finishDownload(key,false);
                    if (e instanceof Opds.RequestException || e instanceof java.net.SocketTimeoutException)
                        Toast.makeText(this,catalogLoadError(e),Toast.LENGTH_LONG).show();
                    else toastError(R.string.error_download_save);
                });
            } finally {
                if (staging != null) staging.delete();
                if (connection != null) connection.close();
            }
        });
    }

    private static OutputStream checkedBookOutput(android.os.ParcelFileDescriptor file,long expected)
            throws java.io.IOException {
        if (file == null) throw new java.io.IOException("No writable stream");
        return BookArchive.checkedOutput(new android.os.ParcelFileDescriptor.AutoCloseOutputStream(file),
                file.getFileDescriptor(),expected,BookArchive.MAX_BOOK_BYTES);
    }

    private void finishDownload(String key,boolean success) {
        activeDownloads.remove(key);
        pruneLibraryPermissions();
        if (!success) failedDownloads.add(key);
        updateDownloadButton(key);
    }

    private List<String> displayAuthors(List<String> names, int order) {
        if (order == 0) return names;
        List<String> result = new ArrayList<>(names.size());
        for (String name : names) {
            String[] parts = name.split(",",2);
            if (order == 2 && parts.length == 2) result.add(parts[1].trim() + " " + parts[0].trim());
            else if (order == 1 && parts.length == 1 && name.lastIndexOf(' ') > 0) {
                int boundary = name.lastIndexOf(' ');
                result.add(name.substring(boundary+1)+", "+name.substring(0,boundary));
            } else result.add(name);
        }
        return result;
    }

    private static String safeName(String value) {
        String name = value.replaceAll("[/\\\\:\\p{Cntrl}*?<>|\" ]+"," ").trim();
        if (name.length() > 100) name = name.substring(0,100).trim();
        return name.isEmpty() ? "Book" : name;
    }

    static final class FileEntry {
        final String id, name, mime;
        final long modified, size;
        String parentId;
        Uri tree;
        volatile LibraryMetadata.Book book = new LibraryMetadata.Book();
        volatile boolean metadataLoaded;
        int count = -1;
        TextView countLabel;
        android.widget.FrameLayout rowView;
        ImageView coverView;
        String title() { return book.title.isEmpty() ? name : book.title; }
        FileEntry(Cursor cursor) {
            id = cursor.getString(cursor.getColumnIndexOrThrow("document_id"));
            name = cursor.getString(cursor.getColumnIndexOrThrow("_display_name"));
            mime = cursor.getString(cursor.getColumnIndexOrThrow("mime_type"));
            int dateColumn = cursor.getColumnIndex("last_modified");
            int sizeColumn = cursor.getColumnIndex("_size");
            modified = dateColumn < 0 ? 0 : cursor.getLong(dateColumn);
            size = sizeColumn < 0 ? 0 : cursor.getLong(sizeColumn);
        }
        FileEntry() {
            id = null;
            name = "..";
            mime = DocumentsContract.Document.MIME_TYPE_DIR;
            modified = 0;
            size = 0;
        }
        FileEntry(FileEntry source) {
            id = source.id;
            name = source.name;
            mime = source.mime;
            modified = source.modified;
            size = source.size;
            tree = source.tree;
            parentId = source.parentId;
            LibraryMetadata.Book details = source.book;
            book.title = details.title;
            book.author = details.author;
            book.series = details.series;
            book.sortingMetadataValid = details.sortingMetadataValid;
        }
        boolean folder() { return DocumentsContract.Document.MIME_TYPE_DIR.equals(mime); }
    }

    private void library(Uri tree, String id, String title, String query) {
        library(tree,id,title,query,false,false,0);
    }

    private static final class LibraryScreen {
        final Uri tree;
        boolean forceFresh;
        final boolean searchResults;
        TextView heading, subtitle;
        ImageButton scan, search, settings;
        String id;
        String normalHeading;
        int[] page;
        Runnable refresh;
        Runnable pageRefresh;
        boolean scanDone;
        int scanDoneToken;

        LibraryScreen(Uri tree,boolean searchResults) {
            this.tree = tree;
            this.searchResults = searchResults;
        }
    }

    private static final class LibraryScan {
        final android.os.CancellationSignal cancellation = new android.os.CancellationSignal();
        int percent;
        java.util.concurrent.Future<?> task;

        void cancel() {
            if (task != null) {
                task.cancel(true);
                cancellation.cancel();
            }
        }
    }

    private void updateLibraryScan(LibraryScreen view) {
        LibraryScan job = libraryScans.get(view.tree);
        view.heading.setText(job == null || view.searchResults ? view.normalHeading
                : local("Refreshing:")+" "+job.percent+"%");
        if (view.scan == null) return;
        boolean sd = onSdCard(view.tree);
        int resource = job != null ? (sd ? R.drawable.memory_card_rescan : R.drawable.ic_title_bar_rescan)
                : view.scanDone ? (sd ? R.drawable.memory_card_scan_progress_done : R.drawable.ic_scan_progress_done)
                : (sd ? R.drawable.memory_card_md : R.drawable.ic_title_bar_reader);
        if (!Integer.valueOf(resource).equals(view.scan.getTag())) {
            view.scan.setTag(resource);
            view.scan.setImageResource(resource);
            if (view.scan.getDrawable() instanceof android.graphics.drawable.AnimationDrawable)
                ((android.graphics.drawable.AnimationDrawable)view.scan.getDrawable()).start();
        }
        view.scan.setContentDescription(local(job == null ? "Refresh the library or stop the refresh" : "Stop"));
    }

    private void toggleLibraryScan(LibraryScreen view) {
        Uri tree = view.tree;
        LibraryScan previous = libraryScans.remove(tree);
        if (previous != null) {
            previous.cancel();
            view.scanDone = false;
            view.scanDoneToken++;
            updateLibraryScan(view);
            return;
        }
        LibraryScan job = new LibraryScan();
        view.scanDone = false;
        view.scanDoneToken++;
        libraryScans.put(tree,job);
        updateLibraryScan(view);
        startLibraryScan(tree,job);
    }

    private void startLibraryScan(Uri tree,LibraryScan job) {
        if (pendingLibraryFileChanges.containsKey(tree)) return;
        int revision = folderCountsRevision;
        job.task = scanner.submit(() -> {
            java.util.Map<String,Integer> counts = null;
            try { counts = scanLibrary(tree,job); }
            catch (Exception failure) {
                if (!job.cancellation.isCanceled() && !Thread.currentThread().isInterrupted())
                    android.util.Log.w("OPDSWorld","Library scan stopped: "+failure.getClass().getSimpleName());
            }
            java.util.Map<String,Integer> result = counts;
            runOnUiThread(() -> {
                if (isDestroyed() || libraryScans.get(tree) != job) return;
                libraryScans.remove(tree);
                if (result != null && revision == folderCountsRevision) {
                    SharedPreferences.Editor editor = replaceFolderCounts(tree);
                    result.forEach((folder,count) -> editor.putInt(folderCountKey(tree,folder),count));
                    editor.apply();
                }
                LibraryScreen active = libraryScreen;
                if (active == null || !tree.equals(active.tree)) return;
                active.scanDone = result != null;
                int doneToken = ++active.scanDoneToken;
                updateLibraryScan(active);
                if (active.scanDone && active.scan != null) {
                    android.graphics.drawable.Drawable doneIcon = active.scan.getDrawable();
                    active.scan.postDelayed(() -> {
                        if (isDestroyed() || libraryScreen != active || active.scanDoneToken != doneToken
                                || active.scan.getDrawable() != doneIcon || libraryScans.containsKey(tree)) return;
                        active.scanDone = false;
                        updateLibraryScan(active);
                    },2000);
                }
                if (result != null) {
                    active.forceFresh = true;
                    active.refresh.run();
                } else toastError(R.string.error_page);
            });
        });
    }

    private void pauseLibraryScanForFileChange(Uri tree) {
        pendingLibraryFileChanges.merge(tree,1,Integer::sum);
        LibraryScan job = libraryScans.get(tree);
        if (job != null && job.task != null) {
            libraryScans.put(tree,new LibraryScan());
            job.cancel();
        }
    }

    private void resumeLibraryScanAfterFileChange(Uri tree) {
        int remaining = pendingLibraryFileChanges.get(tree)-1;
        if (remaining > 0) {
            pendingLibraryFileChanges.put(tree,remaining);
            return;
        }
        pendingLibraryFileChanges.remove(tree);
        LibraryScan job = libraryScans.get(tree);
        if (!isDestroyed() && job != null && job.task == null) startLibraryScan(tree,job);
    }

    private void invalidateLibraryIndex(Uri tree) {
        synchronized (libraryIndexRevisions) {
            libraryIndexRevisions.edit().putString(tree.toString(),java.util.UUID.randomUUID().toString()).apply();
        }
    }

    private void indexDownloadedBook(Uri tree,Uri document,String parent) {
        String revision = libraryIndexRevision(tree);
        metadataLock.lock();
        try {
            if (libraryIndex.isCurrent(tree,revision)) {
                String[] columns = {"document_id","_display_name","mime_type","last_modified","_size"};
                FileEntry file;
                try (Cursor cursor = getContentResolver().query(document,columns,null,null,null)) {
                    if (cursor == null || !cursor.moveToFirst()) throw new java.io.IOException("Book unavailable");
                    file = new FileEntry(cursor);
                }
                file.tree = tree;
                file.parentId = parent;
                file.book = metadata.read(document,file.name,file.modified,file.size);
                synchronized (libraryIndexRevisions) {
                    if (revision.equals(libraryIndexRevision(tree))) {
                        String next = java.util.UUID.randomUUID().toString();
                        if (libraryIndex.addDownload(tree,revision,"2:"+next,file)) {
                            libraryIndexRevisions.edit().putString(tree.toString(),next).apply();
                            return;
                        }
                    }
                }
            }
        } catch (Exception ignored) {
            // A provider or index failure falls back to a normal scan.
        } finally {
            metadataLock.unlock();
        }
        invalidateLibraryIndex(tree);
    }

    private void discardPreviousLibrary(Uri tree) {
        invalidateLibraryIndex(tree);
        libraryIndexRevisions.edit().putBoolean("discard:"+tree,true).apply();
        LibraryScan job = libraryScans.remove(tree);
        if (job != null) job.cancel();
        if (listing != null) listing.cancel(true);
        clearFolderCounts(tree);
    }

    private void queueLibraryDiscard(Uri tree) {
        metadataWorker.execute(() -> {
            metadataLock.lock();
            try {
                try {
                    JSONArray configured = new JSONArray(data.getString("sources","[]"));
                    boolean inUse = false;
                    for (int i = 0; i < configured.length(); i++) {
                        if (tree.toString().equals(configured.getJSONObject(i).optString("tree"))) {
                            inUse = true;
                            break;
                        }
                    }
                    if (!inUse) {
                        java.util.Set<String> oldKeys = libraryIndex.cacheKeys(tree);
                        metadata.prune(tree,java.util.Collections.emptySet(),oldKeys);
                        libraryIndex.remove(tree);
                    }
                    libraryIndexRevisions.edit().remove("discard:"+tree).apply();
                } catch (org.json.JSONException | android.database.sqlite.SQLiteException ignored) {
                    // Retry at the next launch.
                }
            } finally {
                metadataLock.unlock();
            }
        });
    }

    private String libraryIndexRevision(Uri tree) {
        return "2:" + libraryIndexRevisions.getString(tree.toString(),"");
    }

    private void ensureLibraryIndex(Uri tree) throws Exception {
        String revision = libraryIndexRevision(tree);
        while (!libraryIndex.isCurrent(tree,revision)) {
            scanLibrary(tree,null);
            revision = libraryIndexRevision(tree);
        }
    }

    private static final class LibraryContents {
        final java.util.Set<String> seenDocuments = new java.util.HashSet<>();
        final java.util.Set<String> visited = new java.util.HashSet<>();
        final java.util.Map<String,String> parents = new java.util.LinkedHashMap<>();
        final java.util.Map<String,java.util.Map<String,String>> childFolders = new java.util.HashMap<>();
        final java.util.Map<String,Integer> counts = new java.util.HashMap<>();
        final java.util.Map<String,FileEntry> books = new java.util.LinkedHashMap<>();

        boolean matches(LibraryContents other) {
            if (!childFolders.equals(other.childFolders) || !seenDocuments.equals(other.seenDocuments)
                    || !books.keySet().equals(other.books.keySet())) return false;
            for (FileEntry file : books.values()) {
                if (!sameBook(file,other.books.get(file.id))) return false;
            }
            return true;
        }

        static boolean sameBook(FileEntry file,FileEntry other) {
            return other != null && file.modified == other.modified && file.size == other.size
                    && file.name.equals(other.name) && java.util.Objects.equals(file.mime,other.mime)
                    && file.parentId.equals(other.parentId);
        }
    }

    private void checkLibraryScan(Uri tree,String revision,LibraryScan job) throws java.io.InterruptedIOException {
        if (job != null) job.cancellation.throwIfCanceled();
        if (Thread.currentThread().isInterrupted() || !revision.equals(libraryIndexRevision(tree)))
            throw new java.io.InterruptedIOException();
    }

    private LibraryContents readLibraryContents(Uri tree,String revision,LibraryScan job) throws Exception {
        LibraryContents contents = new LibraryContents();
        Deque<String> folders = new ArrayDeque<>();
        folders.add(DocumentsContract.getTreeDocumentId(tree));
        int seen = 0;
        while (!folders.isEmpty()) {
            checkLibraryScan(tree,revision,job);
            String folder = folders.removeFirst();
            if (!contents.visited.add(folder)) continue;
            List<FileEntry> entries;
            try {
                entries = children(tree,folder,contents.seenDocuments,job == null ? null : job.cancellation);
            } catch (RuntimeException error) {
                checkLibraryScan(tree,revision,job);
                throw new java.io.IOException("Folder provider did not return a listing",error);
            }
            for (FileEntry file : entries) {
                if (++seen > 100000) throw new java.io.IOException("Library item limit");
                if (file.folder()) {
                    if (!contents.visited.contains(file.id) && contents.parents.putIfAbsent(file.id,folder) == null) {
                        contents.childFolders.computeIfAbsent(folder,key -> new java.util.HashMap<>()).put(file.id,file.name);
                        folders.addLast(file.id);
                    }
                } else {
                    contents.books.put(file.id,file);
                    contents.counts.merge(folder,1,Integer::sum);
                }
            }
        }
        checkLibraryScan(tree,revision,job);
        return contents;
    }

    private java.util.Map<String,Integer> scanLibrary(Uri tree,LibraryScan job) throws Exception {
        String revision = libraryIndexRevision(tree);
        java.util.Map<String,?> savedDownloads = data.getAll();
        LibraryContents contents = null;
        LibraryContents processed = null;
        int previous = 0;
        for (int attempt = 0; attempt < 5; attempt++) {
            checkLibraryScan(tree,revision,job);
            if (contents == null) {
                try {
                    contents = readLibraryContents(tree,revision,job);
                } catch (java.io.IOException | IllegalArgumentException error) {
                    checkLibraryScan(tree,revision,job);
                    if (attempt == 4) throw error;
                    Thread.sleep(250);
                    continue;
                }
            }
            int read = 0;
            for (FileEntry file : contents.books.values()) {
                checkLibraryScan(tree,revision,job);
                FileEntry old = processed == null ? null : processed.books.get(file.id);
                if (LibraryContents.sameBook(file,old)) {
                    file.book = old.book;
                } else {
                    Uri document = DocumentsContract.buildDocumentUriUsingTree(tree,file.id);
                    metadataLock.lockInterruptibly();
                    try {
                        checkLibraryScan(tree,revision,job);
                        file.book = metadata.read(document,file.name,file.modified,file.size);
                    } finally {
                        metadataLock.unlock();
                    }
                }
                if (job == null) continue;
                // Reserve 100% for the completed index, including the final tree check.
                int percent = ++read*99/contents.books.size();
                if (percent <= previous) continue;
                previous = percent;
                runOnUiThread(() -> {
                    if (libraryScans.get(tree) != job || isDestroyed()) return;
                    job.percent = percent;
                    if (libraryScreen != null && tree.equals(libraryScreen.tree)) updateLibraryScan(libraryScreen);
                });
            }
            processed = contents;
            try {
                contents = readLibraryContents(tree,revision,job);
            } catch (java.io.IOException | IllegalArgumentException error) {
                checkLibraryScan(tree,revision,job);
                if (attempt == 4) throw error;
                contents = null;
                Thread.sleep(250);
                continue;
            }
            if (processed.matches(contents)) {
                return commitLibraryScan(tree,revision,job,processed,savedDownloads);
            }
            Thread.sleep(250);
        }
        throw new java.io.IOException("Library changed during scanning");
    }

    private java.util.Map<String,Integer> commitLibraryScan(Uri tree,String revision,LibraryScan job,
            LibraryContents contents,java.util.Map<String,?> savedDownloads) throws Exception {
        java.util.Set<String> retainedCache = new java.util.HashSet<>();
        List<FileEntry> books = new ArrayList<>(contents.books.values());
        for (FileEntry file : books) {
            checkLibraryScan(tree,revision,job);
            Uri document = DocumentsContract.buildDocumentUriUsingTree(tree,file.id);
            retainedCache.add(LibraryMetadata.cacheKey(document,file.name,file.modified,file.size));
        }
        metadataLock.lockInterruptibly();
        try {
            checkLibraryScan(tree,revision,job);
            if (!isLibraryMounted(tree,getSystemService(android.os.storage.StorageManager.class).getStorageVolumes()))
                throw new java.io.IOException("Library volume is unavailable");
            java.util.Set<String> oldKeys = libraryIndex.cacheKeys(tree);
            synchronized (folderSnapshotsLock) {
                java.util.Set<String> stale = libraryIndex.replace(tree,revision,contents.parents,books,contents.childFolders);
                if (!stale.isEmpty()) {
                    for (String parent : stale) folderSnapshots.remove(List.of(tree.toString(),parent,revision));
                    folderSnapshotsRevision++;
                }
            }
            metadata.prune(tree,retainedCache,oldKeys);
        } finally {
            metadataLock.unlock();
        }
        clearMissingDownloads(tree,revision,savedDownloads,contents.seenDocuments,contents.visited);
        accumulateFolderCounts(contents.parents,contents.counts);
        return contents.counts;
    }

    private void library(Uri tree, String id, String title, String query, boolean byMetadata,
                         boolean currentFolder,int initialPage) {
        if (listing != null) listing.cancel(true);
        String header = title;
        String subtitle = local("Books");
        for (JSONObject source : sources) {
            if (!tree.toString().equals(source.optString("tree"))) continue;
            if (id.equals(DocumentsContract.getTreeDocumentId(tree))) {
                String description = source.optString("description");
                if (!description.trim().isEmpty()) subtitle = description;
            } else {
                header = source.optString("name",title);
                subtitle = title;
            }
            break;
        }
        boolean searchResults = !query.isEmpty();
        String normalHeading = searchResults ? local("Search") : header;
        String folderSubtitle = searchResults ? local("Search for")+" «"+query+"»" : subtitle;
        boolean reuse = libraryScreen != null && tree.equals(libraryScreen.tree)
                && searchResults == libraryScreen.searchResults;
        boolean sameFolder = reuse && !searchResults && id.equals(libraryScreen.id);
        if (!reuse) {
            screenWithDisplayTitle(normalHeading,true);
            libraryScreen = new LibraryScreen(tree,searchResults);
            libraryScreen.heading = (TextView) toolbar.getChildAt(toolbar.getChildCount()-1);
            libraryScreen.subtitle = addSubtitle(folderSubtitle);
            if (searchResults) headerIcon(R.drawable.button_search);
        } else if (!sameFolder) {
            generation++;
            flipPage = null;
            footer.removeAllViews();
        }
        LibraryScreen view = libraryScreen;
        int[] currentPage = sameFolder ? view.page : new int[]{initialPage};
        view.id = id;
        view.page = currentPage;
        int request = ++libraryRequest;
        Runnable refresh = () -> library(tree,id,title,query,byMetadata,currentFolder,currentPage[0]);
        view.normalHeading = normalHeading;
        view.refresh = refresh;
        boolean sdCard = onSdCard(tree);
        if (sdCard) volumeRefresh = refresh;
        if (sdCard && !isLibraryMounted(tree,getSystemService(android.os.storage.StorageManager.class)
                .getStorageVolumes())) {
            libraryScreen = null;
            flipPage = null;
            body.removeAllViews();
            footer.removeAllViews();
            view.heading.setText(normalHeading);
            view.subtitle.setText(folderSubtitle);
            body.addView(label("Memory card is not connected",16));
            return;
        }
        int restingIcon = sdCard ? R.drawable.memory_card_md : R.drawable.ic_title_bar_reader;
        if (!reuse) {
            if (!searchResults) {
                view.scan = iconButton(restingIcon,"Refresh the library or stop the refresh",() -> {});
                addToolbarIcon(view.scan,1);
            }
            view.search = iconButton(searchResults ? R.drawable.button_edit : R.drawable.button_search,
                    searchResults ? "Edit search" : "Search",() -> {});
            addToolbarIcon(view.search);
            view.settings = iconButton(R.drawable.ic_title_bar_preferences,"Settings",() -> {});
            addToolbarIcon(view.settings);
        }
        ImageButton scan = view.scan;
        Runnable startSearch = () -> searchForm(searchResults ? query : data.getString("lastLibrarySearch",""),
                data.getBoolean("librarySearchByMetadata",!searchResults || byMetadata),true,
                data.getBoolean("librarySearchCurrentFolder",currentFolder),searchResults,refresh,
                (search,metadataSearch,onlyCurrentFolder) ->
                        library(tree,id,title,search,metadataSearch,onlyCurrentFolder,0));
        view.search.setOnClickListener(v -> startSearch.run());
        if (scan != null) scan.setOnClickListener(v -> toggleLibraryScan(view));
        view.settings.setOnClickListener(v -> {
            back.push(refresh);
            openSettings(1);
        });
        updateLibraryScan(view);
        int ticket = generation;
        int countsRevision = folderCountsRevision;
        boolean scanRunning = libraryScans.containsKey(tree);
        java.util.Set<Uri> searchTrees = new java.util.LinkedHashSet<>();
        searchTrees.add(tree);
        boolean allLibraries = searchResults && byMetadata && !currentFolder;
        if (allLibraries) {
            List<android.os.storage.StorageVolume> volumes = getSystemService(android.os.storage.StorageManager.class)
                    .getStorageVolumes();
            for (JSONObject source : sources) {
                if (!source.has("tree")) continue;
                Uri candidate = Uri.parse(source.optString("tree"));
                if (DocumentsContract.isTreeUri(candidate) && isLibraryMounted(candidate,volumes))
                    searchTrees.add(candidate);
            }
        }
        int sortMode = data.getInt("sort",0);
        boolean metadataEnabled = data.getBoolean("autoMetadata",true) || byMetadata;
        boolean sortByMetadata = !searchResults && metadataEnabled && sortMode >= 2 && sortMode <= 4;
        if (loadingHeading == view.subtitle) stopLoadingDots();
        view.subtitle.setText(folderSubtitle);
        Runnable showFolderLoading = () -> {
            if (generation == ticket && request == libraryRequest && !isDestroyed())
                animateLoadingHeading(view.subtitle);
        };
        if (searchResults || !sameFolder) {
            body.removeAllViews();
            if (searchResults) animateLoadingHeading(view.subtitle,"Search");
            else view.subtitle.postDelayed(showFolderLoading,150);
        }
        boolean forceFresh = view.forceFresh;
        view.forceFresh = false;
        boolean showCounts = !searchResults && data.getBoolean("folderCounts",true);
        boolean descending = data.getBoolean("descending",false);
        boolean addParent = !searchResults && !id.equals(DocumentsContract.getTreeDocumentId(tree));
        String revision = sortByMetadata ? libraryIndexRevision(tree) : "";
        List<String> snapshotKey = List.of(tree.toString(),id,revision);
        long snapshotsRevision = folderSnapshotsRevision;
        List<FileEntry> snapshot = sortByMetadata ? folderSnapshots.get(snapshotKey) : null;
        java.util.function.Consumer<List<FileEntry>> render = entries -> runOnUiThread(() -> {
            if (generation != ticket || request != libraryRequest || isDestroyed()) return;
            view.subtitle.removeCallbacks(showFolderLoading);
            if (loadingHeading == view.subtitle) stopLoadingDots();
            view.subtitle.setText(folderSubtitle);
            updateLibraryScan(view);
            useLayout("Library");
            java.util.concurrent.atomic.AtomicInteger pageRevision = new java.util.concurrent.atomic.AtomicInteger();
            view.pageRefresh = usePages(entries.size(),currentPage,(start,end) -> {
                List<FileEntry> visible = entries.subList(start,end);
                int revisionAtStart = pageRevision.incrementAndGet();
                java.util.function.BooleanSupplier current = () -> request == libraryRequest
                        && ticket == generation && revisionAtStart == pageRevision.get();
                Runnable displayRows = () -> {
                    for (FileEntry file : visible) {
                        if (file.id == null) {
                            android.widget.FrameLayout parent = libraryRow(file,() -> {
                                if (generation == ticket) onBackPressed();
                            },ticket);
                            parent.setContentDescription(local("Parent folder"));
                            continue;
                        }
                        Uri document = DocumentsContract.buildDocumentUriUsingTree(file.tree,file.id);
                        android.widget.FrameLayout item = libraryRow(file,() -> {
                            if (generation != ticket || pendingFileChanges.contains(document)) return;
                            if (file.folder()) {
                                back.push(refresh);
                                library(tree,file.id,file.name,"");
                            } else open(document,MIMES[format(file.name,file.mime)]);
                        },ticket);
                        item.setOnLongClickListener(anchor -> {
                            if (generation != ticket || pendingFileChanges.contains(document)) return true;
                            fileMenu(anchor,document,file.tree,file);
                            return true;
                        });
                    }
                };
                List<FileEntry> pending = new ArrayList<>();
                if (!searchResults && metadataEnabled) {
                    for (FileEntry file : visible) {
                        if (file.folder() || file.metadataLoaded) continue;
                        int fileFormat = format(file.name,file.mime);
                        if (fileFormat == 0 || fileFormat == 1) pending.add(file);
                    }
                }
                if (pending.isEmpty()) {
                    displayRows.run();
                    return;
                }
                metadataWorker.execute(() -> {
                    for (FileEntry file : pending) {
                        if (!current.getAsBoolean()) return;
                        if (file.metadataLoaded) continue;
                        Uri document = DocumentsContract.buildDocumentUriUsingTree(tree,file.id);
                        LibraryMetadata.Book details;
                        metadataLock.lock();
                        try {
                            if (!current.getAsBoolean()) return;
                            details = metadata.read(document,file.name,file.modified,file.size);
                        } finally {
                            metadataLock.unlock();
                        }
                        if (details.cover != null) cacheBookCover(details.cover.getPath());
                        if (sortByMetadata) file.book.cover = details.cover;
                        else file.book = details;
                        file.metadataLoaded = true;
                    }
                    runOnUiThread(() -> {
                        if (current.getAsBoolean() && !isDestroyed()) displayRows.run();
                    });
                });
            });
        });
        List<FileEntry> immediatePreview = new ArrayList<>();
        if (snapshot != null && !forceFresh) {
            for (FileEntry file : snapshot) immediatePreview.add(new FileEntry(file));
            prepareFolderPreview(immediatePreview,tree,sortMode,descending,showCounts,addParent);
            render.accept(immediatePreview);
        }
        listing = worker.submit(() -> {
            List<FileEntry> entries = new ArrayList<>();
            String match = query.toLowerCase(Locale.ROOT);
            try {
                List<FileEntry> savedListing = snapshot != null ? snapshot : sortByMetadata
                        ? libraryIndex.folderListing(tree,id,revision) : java.util.Collections.emptyList();
                java.util.Map<String,FileEntry> savedById = new java.util.HashMap<>();
                for (FileEntry file : savedListing) {
                    savedById.put(file.id,file);
                }
                List<FileEntry> preview = immediatePreview;
                if (snapshot == null && !savedListing.isEmpty() && !forceFresh) {
                    synchronized (folderSnapshotsLock) {
                        if (snapshotsRevision == folderSnapshotsRevision) folderSnapshots.put(snapshotKey,savedListing);
                    }
                    preview = new ArrayList<>(savedListing.size());
                    for (FileEntry file : savedListing) preview.add(new FileEntry(file));
                    prepareFolderPreview(preview,tree,sortMode,descending,showCounts,addParent);
                    render.accept(preview);
                }
                java.util.Set<Uri> matchedDocuments = allLibraries ? new java.util.HashSet<>() : null;
                if (searchResults) {
                    for (Uri root : searchTrees) {
                        String start = currentFolder ? id : DocumentsContract.getTreeDocumentId(root);
                        try {
                            if (!libraryIndex.isCurrent(root,libraryIndexRevision(root))) {
                                scanner.submit(() -> {
                                    ensureLibraryIndex(root);
                                    return null;
                                }).get();
                            }
                            for (FileEntry file : libraryIndex.search(root,start,match,byMetadata,metadataEnabled)) {
                                if (matchedDocuments == null || matchedDocuments.add(
                                        DocumentsContract.buildDocumentUri(root.getAuthority(),file.id))) {
                                    entries.add(file);
                                }
                            }
                        } catch (InterruptedException stopped) {
                            Thread.currentThread().interrupt();
                            return;
                        } catch (Exception error) {
                            if (root.equals(tree)) throw error;
                        }
                    }
                } else {
                    for (FileEntry file : children(tree,id)) {
                        if (Thread.currentThread().isInterrupted()) return;
                        if (file.folder()) {
                            if (showCounts) file.count = folderCounts.getInt(folderCountKey(tree,file.id),-1);
                        }
                        entries.add(file);
                    }
                }
                boolean listingChanged = entries.size() != savedListing.size();
                if (sortByMetadata) {
                    List<FileEntry> missingMetadata = new ArrayList<>();
                    for (FileEntry file : entries) {
                        if (Thread.currentThread().isInterrupted() || request != libraryRequest || ticket != generation) return;
                        FileEntry saved = savedById.get(file.id);
                        boolean unchanged = saved != null && saved.modified == file.modified && saved.size == file.size
                                && saved.name.equals(file.name) && java.util.Objects.equals(saved.mime,file.mime);
                        listingChanged |= !unchanged;
                        if (file.folder()) continue;
                        if (unchanged && saved.book.sortingMetadataValid && file.modified > 0 && file.size >= 0) {
                            file.book.title = saved.book.title;
                            file.book.author = saved.book.author;
                            file.book.series = saved.book.series;
                            file.book.sortingMetadataValid = true;
                        } else {
                            missingMetadata.add(file);
                            listingChanged = true;
                        }
                    }
                    readSortingMetadata(tree,missingMetadata);
                }
                if (Thread.currentThread().isInterrupted()) return;
                List<FileEntry> displayed = preview;
                if (savedListing.isEmpty() || forceFresh) {
                    sortLibraryEntries(entries,sortMode >= 2 && !searchResults && !sortByMetadata ? 0 : sortMode,descending);
                    if (addParent) entries.add(0,new FileEntry());
                    displayed = entries;
                    render.accept(displayed);
                }
                if (sortByMetadata && request == libraryRequest && revision.equals(libraryIndexRevision(tree))) {
                    int start = displayed == entries && addParent ? 1 : 0;
                    List<FileEntry> current = entries.subList(start,entries.size());
                    synchronized (folderSnapshotsLock) {
                        if (snapshotsRevision == folderSnapshotsRevision) {
                            if (listingChanged) libraryIndex.saveFolderListing(tree,id,revision,current);
                            if (listingChanged || snapshot == null || forceFresh) {
                                if (current.isEmpty()) folderSnapshots.remove(snapshotKey);
                                else {
                                    List<FileEntry> detached = new ArrayList<>(current.size());
                                    for (FileEntry file : current) detached.add(new FileEntry(file));
                                    folderSnapshots.put(snapshotKey,detached);
                                }
                            }
                        }
                    }
                }
                List<FileEntry> entriesForCounts = showCounts && !scanRunning
                        ? displayed : java.util.Collections.emptyList();
                if (showCounts && !scanRunning) {
                    int remaining = 100000;
                    for (FileEntry file : entriesForCounts) {
                        if (Thread.currentThread().isInterrupted() || ticket != generation || request != libraryRequest) break;
                        if (!file.folder() || file.id == null) continue;
                        java.util.Map<String,Integer> counts = java.util.Collections.emptyMap();
                        if (remaining > 0) {
                            int[] budget = {remaining};
                            try {
                                counts = countFolderBooks(tree,file.id,budget);
                            } catch (Exception ignored) {}
                            remaining = budget[0];
                        }
                        java.util.Map<String,Integer> newCounts = counts;
                        int result = newCounts.getOrDefault(file.id,-2);
                        runOnUiThread(() -> {
                            if (generation != ticket || request != libraryRequest || isDestroyed()
                                    || countsRevision != folderCountsRevision || libraryScans.containsKey(tree)) return;
                            if (result >= 0) {
                                SharedPreferences.Editor editor = folderCounts.edit();
                                newCounts.forEach((folder,count) -> editor.putInt(folderCountKey(tree,folder),count));
                                editor.apply();
                            } else if (file.count >= 0) {
                                return;
                            }
                            file.count = result;
                            if (file.countLabel != null) file.countLabel.setText(folderCountText(result));
                        });
                    }
                }
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
            } catch (Exception e) {
                runOnUiThread(() -> {
                    if (generation != ticket || request != libraryRequest || isDestroyed()) return;
                    view.subtitle.removeCallbacks(showFolderLoading);
                    if (loadingHeading == view.subtitle) stopLoadingDots();
                    updateLibraryScan(view);
                    view.subtitle.setText(folderSubtitle);
                    showLibraryLoadError(tree,refresh,e);
                });
            }
        });
    }

    private void prepareFolderPreview(List<FileEntry> entries,Uri tree,int sortMode,boolean descending,
                                      boolean showCounts,boolean addParent) {
        if (showCounts) {
            for (FileEntry file : entries) {
                if (file.folder()) file.count = folderCounts.getInt(folderCountKey(tree,file.id),-1);
            }
        }
        sortLibraryEntries(entries,sortMode,descending);
        if (addParent) entries.add(0,new FileEntry());
    }

    private void readSortingMetadata(Uri tree,List<FileEntry> books) throws Exception {
        int lanes = Math.min(SORT_METADATA_THREADS,books.size());
        List<java.util.concurrent.Callable<Void>> tasks = new ArrayList<>(lanes);
        for (int lane = 0; lane < lanes; lane++) {
            int first = lane;
            tasks.add(() -> {
                for (int i = first; i < books.size() && !Thread.currentThread().isInterrupted(); i += lanes) {
                    FileEntry file = books.get(i);
                    Uri document = DocumentsContract.buildDocumentUriUsingTree(tree,file.id);
                    file.book = metadata.readForSorting(document,file.name,file.modified,file.size);
                }
                return null;
            });
        }
        for (java.util.concurrent.Future<Void> task : sortMetadataWorker.invokeAll(tasks)) task.get();
    }

    private void showLibraryLoadError(Uri tree,Runnable retry,Exception error) {
        StackTraceElement[] frames = error.getStackTrace();
        android.util.Log.w("OPDSWorld","Unable to list library: "+error.getClass().getSimpleName()
                +(frames.length == 0 ? "" : " at "+frames[0]));
        body.removeAllViews();
        footer.removeAllViews();
        flipPage = null;
        LinearLayout notice = new LinearLayout(this);
        notice.setOrientation(LinearLayout.VERTICAL);
        notice.setPadding(dp(10),dp(10),dp(10),dp(10));
        body.addView(notice);
        notice.addView(literalLabel(localizedString(error instanceof SecurityException
                ? R.string.error_folder_access : R.string.error_library_read),16));
        notice.addView(formButton("Retry",retry));
        for (int i = 0; i < sources.size(); i++) {
            if (!tree.toString().equals(sources.get(i).optString("tree"))) continue;
            JSONObject source = sources.get(i);
            notice.addView(formButton("Change folder",() -> pickLibraryFolder(source)));
            break;
        }
    }

    private TextView addSubtitle(String title) {
        LinearLayout band = new LinearLayout(this);
        band.setOrientation(LinearLayout.VERTICAL);
        strip(band);
        TextView caption = literalLabel(title,14);
        caption.setGravity(android.view.Gravity.CENTER);
        caption.setSingleLine();
        caption.setEllipsize(android.text.TextUtils.TruncateAt.END);
        band.addView(caption,new LinearLayout.LayoutParams(-1,textControlHeight(30,18)));
        divider(band);
        chrome.addView(band,2);
        return caption;
    }

    private interface SearchAction {
        void run(String query,boolean byMetadata,boolean currentFolder);
    }

    private void searchForm(String query,boolean byMetadata,boolean library,boolean currentFolder,
                            boolean editing,Runnable restore,SearchAction search) {
        back.push(restore);
        screen(library ? "Search library" : "Search catalog");
        ImageView glass = new ImageView(this);
        glass.setImageResource(R.drawable.button_search);
        glass.setPadding(dp(7),dp(6),dp(7),dp(6));
        if (darkTheme()) glass.setColorFilter(ink);
        addToolbarIcon(glass,1);
        footer.setVisibility(View.GONE);
        footerDivider.setVisibility(View.GONE);
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(11),dp(11),dp(11),dp(10));
        body.addView(form);
        TextView prompt = label("What are we looking for?",14);
        prompt.setGravity(android.view.Gravity.CENTER_VERTICAL);
        form.addView(prompt,new LinearLayout.LayoutParams(-1,-2));
        prompt.setMinHeight(dp(34));
        EditText field = styledInput("",query,android.text.InputType.TYPE_CLASS_TEXT);
        field.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH);
        form.addView(field,new LinearLayout.LayoutParams(-1,textControlHeight(30,18)));
        android.widget.RadioGroup modes = new android.widget.RadioGroup(this);
        modes.setPadding(0,dp(10),0,0);
        android.widget.RadioButton title = new android.widget.RadioButton(this);
        android.widget.RadioButton filename = new android.widget.RadioButton(this);
        title.setText(local("By title or author"));
        filename.setText(local("By file name"));
        for (android.widget.RadioButton option : new android.widget.RadioButton[]{title,filename}) {
            option.setId(View.generateViewId());
            option.setBackground(null);
            option.setButtonDrawable(R.drawable.radio_button_button);
            option.setPaddingRelative(option.getPaddingStart()+dp(6),option.getPaddingTop(),
                    option.getPaddingEnd(),option.getPaddingBottom());
            setScaledTextSize(option,14);
            option.setTextColor(ink);
            option.setButtonTintList(android.content.res.ColorStateList.valueOf(ink));
            modes.addView(option,new android.widget.RadioGroup.LayoutParams(-1,textControlHeight(25,14)));
        }
        modes.check(byMetadata ? title.getId() : filename.getId());
        android.widget.CheckBox folder = new android.widget.CheckBox(this);
        if (library) {
            form.addView(modes);
            folder.setText(local("Only in the current folder"));
            folder.setBackground(null);
            folder.setButtonDrawable(R.drawable.check_box_button);
            folder.setPaddingRelative(folder.getPaddingStart()+dp(6),folder.getPaddingTop(),
                    folder.getPaddingEnd(),folder.getPaddingBottom());
            folder.setChecked(currentFolder);
            setScaledTextSize(folder,14);
            folder.setTextColor(ink);
            folder.setButtonTintList(android.content.res.ColorStateList.valueOf(ink));
            LinearLayout.LayoutParams folderLayout = new LinearLayout.LayoutParams(-1,textControlHeight(25,14));
            folderLayout.topMargin = dp(10);
            form.addView(folder,folderLayout);
            modes.setOnCheckedChangeListener((group,checkedId) ->
                    data.edit().putBoolean("librarySearchByMetadata",checkedId == title.getId()).apply());
            folder.setOnCheckedChangeListener((view,checked) ->
                    data.edit().putBoolean("librarySearchCurrentFolder",checked).apply());
        }
        Runnable submit = () -> {
            String value = field.getText().toString().trim();
            if (value.isEmpty()) return;
            data.edit().putString(library ? "lastLibrarySearch" : "lastCatalogSearch",value).apply();
            hideKeyboard();
            back.pop();
            if (!editing) back.push(restore);
            search.run(value,modes.getCheckedRadioButtonId() == title.getId(),folder.isChecked());
        };
        field.setOnEditorActionListener((view,action,event) -> {
            if (event != null) {
                if (event.getKeyCode() != KeyEvent.KEYCODE_ENTER
                        && event.getKeyCode() != KeyEvent.KEYCODE_NUMPAD_ENTER) return false;
                if (event.getAction() != KeyEvent.ACTION_DOWN || event.getRepeatCount() != 0) return true;
            } else if (action != android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH) return false;
            submit.run();
            return true;
        });
        field.requestFocus();
        field.selectAll();
        showFormKeyboard(field);
    }

    private void showFormKeyboard(EditText field) {
        field.post(() -> {
            if (field.isAttachedToWindow() && field.hasFocus())
                getSystemService(android.view.inputmethod.InputMethodManager.class).showSoftInput(field,
                        android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT);
        });
    }

    private static void sortLibraryEntries(List<FileEntry> entries,int sortMode,boolean descending) {
        FileEntry parent = !entries.isEmpty() && entries.get(0).id == null ? entries.remove(0) : null;
        Comparator<FileEntry> byName = Comparator.comparing(f -> f.name,String.CASE_INSENSITIVE_ORDER);
        Comparator<FileEntry> order;
        switch (sortMode) {
            case 1: order = Comparator.comparingLong(f -> f.modified); break;
            case 2: order = Comparator.comparing(FileEntry::title,String.CASE_INSENSITIVE_ORDER); break;
            case 3: order = Comparator.comparing(f -> f.book.author,String.CASE_INSENSITIVE_ORDER); break;
            case 4: order = Comparator.comparing(f -> f.book.series,String.CASE_INSENSITIVE_ORDER); break;
            default: order = byName;
        }
        order = order.thenComparing(byName);
        if (descending) order = order.reversed();
        entries.sort(Comparator.<FileEntry,Boolean>comparing(f -> !f.folder()).thenComparing(order));
        if (parent != null) entries.add(0,parent);
    }

    private void addPageControls(LinearLayout bar,ImageButton previous,TextView indicator,ImageButton next) {
        int baseHeight = bar.getLayoutParams().height;
        int height = Math.max(baseHeight,panelLineHeight(indicator));
        bar.getLayoutParams().height = height;
        int width = Math.round(baseHeight*1.5f);
        int padding = Math.round(baseHeight*(6f/35));
        int iconSize = pageArrowSize(baseHeight);
        fitPanelIcon(previous,height,iconSize,padding);
        fitPanelIcon(next,height,iconSize,padding);
        bar.addView(previous,new LinearLayout.LayoutParams(width,-1));
        bar.addView(indicator,new LinearLayout.LayoutParams(0,-1,1));
        bar.addView(next,new LinearLayout.LayoutParams(width,-1));
    }

    private int pageArrowSize(int baseHeight) {
        return baseHeight-2*Math.round(baseHeight*(6f/35));
    }

    private Runnable usePages(int count,int[] page,java.util.function.BiConsumer<Integer,Integer> render) {
        int rows = pageRowCount(layoutScope,grid);
        int capacity = rows * (grid ? columns : 1);
        int total = Math.max(1,(count + capacity - 1) / capacity);
        footer.removeAllViews();
        ImageButton previous = iconButton(R.drawable.page_previous,"Previous page",() -> page(-1));
        ImageButton next = iconButton(R.drawable.page_next,"Next page",() -> page(1));
        TextView indicator = label("",14);
        indicator.setGravity(android.view.Gravity.CENTER);
        if (total > 1) addPageControls(footer,previous,indicator,next);
        fixedPages = true;
        scroll.setFillViewport(false);
        scroll.setVerticalScrollBarEnabled(false);
        body.setWeightSum(rows);
        scroll.requestLayout();
        int viewGeneration = generation;
        java.util.function.IntConsumer display = requested -> {
            if (viewGeneration != generation) return;
            page[0] = Math.max(0,Math.min(requested,total-1));
            indicator.setText((page[0]+1)+"/"+total);
            body.removeAllViews();
            gridColumn = 0;
            gridRow = null;
            int start = page[0] * capacity;
            int end = Math.min(start+capacity,count);
            footerDivider.setVisibility(!grid && end-start == rows ? View.GONE : View.VISIBLE);
            render.accept(start,end);
            scroll.scrollTo(0,0);
        };
        flipPage = direction -> {
            if (total > 1) display.accept(Math.floorMod(page[0]+direction,total));
        };
        previous.setOnLongClickListener(view -> { display.accept(0); return true; });
        next.setOnLongClickListener(view -> { display.accept(total-1); return true; });
        display.accept(page[0]);
        return () -> display.accept(page[0]);
    }

    private void addBookSubtitles(FileEntry file,LinearLayout details,boolean gridItem) {
        int mode = data.getInt(gridItem ? "subtitleGrid" : "subtitle",gridItem ? 1 : 3);
        if ((mode == 2 || mode == 3) && !file.book.series.isEmpty()) {
            TextView series = label(file.book.series,gridItem ? 11 : 12);
            series.setTypeface(android.graphics.Typeface.DEFAULT,android.graphics.Typeface.ITALIC);
            if (gridItem) {
                series.setSingleLine(true);
                series.setEllipsize(android.text.TextUtils.TruncateAt.END);
            }
            details.addView(series);
        }
        if ((mode == 1 || mode == 3) && !file.book.author.isEmpty()) {
            TextView author = label(file.book.author,gridItem ? 11 : 12);
            if (gridItem) {
                author.setSingleLine(true);
                author.setEllipsize(android.text.TextUtils.TruncateAt.END);
            }
            details.addView(author);
        }
    }

    private android.graphics.Bitmap cacheBookCover(String path) {
        android.graphics.Bitmap bitmap = covers.get(path);
        if (bitmap == null) {
            bitmap = android.graphics.BitmapFactory.decodeFile(path);
            if (bitmap != null) covers.put(path,bitmap);
        }
        return bitmap;
    }

    private void showBookCover(FileEntry file,java.io.File coverFile,int ticket) {
        ImageView cover = file.coverView;
        android.widget.FrameLayout row = file.rowView;
        String path = coverFile.getPath();
        android.graphics.Bitmap cached = covers.get(path);
        if (cached != null) {
            cover.clearColorFilter();
            ((PlaceholderArtwork)cover).placeholder = false;
            cover.setImageBitmap(cached);
            return;
        }
        artwork.execute(() -> {
            if (generation != ticket) return;
            android.graphics.Bitmap bitmap = cacheBookCover(path);
            runOnUiThread(() -> {
                if (generation != ticket || file.rowView != row || !row.isAttachedToWindow()) return;
                if (bitmap == null) {
                    cover.setImageResource(R.drawable.blank_book_lg_artwork);
                    tintArtwork(cover,R.drawable.blank_book_lg_artwork);
                } else {
                    cover.clearColorFilter();
                    ((PlaceholderArtwork)cover).placeholder = false;
                    cover.setImageBitmap(bitmap);
                }
            });
        });
    }

    private android.widget.FrameLayout libraryRow(FileEntry file,Runnable click,int ticket) {
        int center = android.view.Gravity.CENTER_VERTICAL;
        android.widget.FrameLayout item = new android.widget.FrameLayout(this);
        item.setFocusable(true);
        item.setOnClickListener(v -> click.run());
        boolean gridItem = grid;
        LinearLayout content = new LinearLayout(this) {
            @Override protected void onMeasure(int widthSpec,int heightSpec) {
                if (!gridItem) {
                    resizeListArtwork((LinearLayout.LayoutParams)getChildAt(0).getLayoutParams(),heightSpec);
                }
                super.onMeasure(widthSpec,heightSpec);
            }
        };
        content.setOrientation(grid ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        content.setGravity(center);
        item.addView(content,new android.widget.FrameLayout.LayoutParams(-1,-1));
        PlaceholderArtwork cover = new PlaceholderArtwork(0.90f);
        int resource = file.id == null ? R.drawable.directory_go_up
                : file.folder() ? R.drawable.directory
                : R.drawable.blank_book_lg_artwork;
        boolean filenames = data.getBoolean(grid ? "filenamesGrid" : "filenames",false);
        int fileFormat = format(file.name,file.mime);
        boolean hasBookMetadata = fileFormat == 0 || fileFormat == 1;
        boolean bookLabels = !filenames && hasBookMetadata;
        boolean showCover = !file.folder() && hasBookMetadata;
        java.io.File coverFile = file.book.cover;
        if (showCover && coverFile == null && !file.metadataLoaded && libraryScreen != null
                && !libraryScreen.searchResults && data.getBoolean("autoMetadata",true)) {
            Uri document = DocumentsContract.buildDocumentUriUsingTree(file.tree,file.id);
            coverFile = metadata.cachedCover(document,file.name,file.modified,file.size);
        }
        if (!showCover || coverFile == null) cover.setImageResource(resource);
        cover.setScaleType(ImageView.ScaleType.FIT_CENTER);
        tintArtwork(cover,resource);
        LinearLayout.LayoutParams art = grid ? new LinearLayout.LayoutParams(-1,0,1)
                : new LinearLayout.LayoutParams(0,-1);
        content.addView(cover,art);
        boolean showDetails = !grid || file.folder() || data.getInt("subtitleGrid",1) != 5 || filenames;
        if (grid && showDetails) divider(content);
        LinearLayout details = new LinearLayout(this);
        details.setOrientation(LinearLayout.VERTICAL);
        if (grid) {
            details.setPadding(dp(6),dp(5),dp(6),dp(6));
            details.setMinimumHeight(dp(30));
        }
        if (!showDetails) details.setVisibility(View.GONE);
        content.addView(details,grid ? new LinearLayout.LayoutParams(-1,-2) : new LinearLayout.LayoutParams(0,-2,1));
        String title = !file.folder() && bookLabels && !file.book.title.isEmpty()
                ? file.book.title : libraryFileName(file);
        int titleSize = grid ? 14 : 16;
        TextView name = literalLabel(file.folder() ? title : local(title),titleSize);
        file.rowView = item;
        file.coverView = cover;
        if (grid && file.folder()) name.setGravity(android.view.Gravity.CENTER);
        name.setMaxLines(grid ? 1 : 2);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        details.addView(name);
        if (!showDetails) item.setContentDescription(local(title));
        if (file.folder() && (file.id != null || grid) && data.getBoolean("folderCounts",true)) {
            TextView count = label(folderCountText(file.count),11);
            count.setGravity(grid ? android.view.Gravity.CENTER : android.view.Gravity.START);
            count.setSingleLine(true);
            count.setEllipsize(android.text.TextUtils.TruncateAt.END);
            if (file.id == null) count.setVisibility(View.INVISIBLE);
            else file.countLabel = count;
            details.addView(count);
        }
        if (!file.folder() && bookLabels) addBookSubtitles(file,details,grid);
        if (!file.folder() && data.getBoolean("showFormats",true)) {
            TextView formatLabel = label(FORMATS[fileFormat].toLowerCase(Locale.ROOT),11);
            formatLabel.setPadding(dp(5),dp(2),dp(5),dp(2));
            android.graphics.drawable.GradientDrawable badge = outline(ink,0);
            int topRight = grid ? dp(4) : 0;
            badge.setCornerRadii(new float[]{0,0,topRight,topRight,0,0,dp(4),dp(4)});
            formatLabel.setBackground(badge);
            android.widget.FrameLayout.LayoutParams badgeSpace = new android.widget.FrameLayout.LayoutParams(-2,-2,
                    android.view.Gravity.TOP | android.view.Gravity.END);
            if (!grid) badgeSpace.topMargin = -dp(1);
            item.addView(formatLabel,badgeSpace);
        }
        placePagedItem(item);
        if (showCover && coverFile != null) showBookCover(file,coverFile,ticket);
        return item;
    }

    private void resizeListArtwork(LinearLayout.LayoutParams artwork,int rowHeightSpec) {
        boolean rowSized = View.MeasureSpec.getMode(rowHeightSpec) == View.MeasureSpec.EXACTLY;
        artwork.width = rowSized ? Math.round(View.MeasureSpec.getSize(rowHeightSpec)*0.75f) : 0;
        artwork.setMarginEnd(Math.round(artwork.width*0.05f));
        artwork.height = rowSized ? -1 : 0;
    }

    private final class PlaceholderArtwork extends ImageView {
        boolean placeholder = true;

        private final float loadedScale;

        PlaceholderArtwork(float loadedScale) {
            super(ShelfActivity.this);
            this.loadedScale = loadedScale;
        }

        @Override protected void onDraw(android.graphics.Canvas canvas) {
            float scale = placeholder ? 0.70f : loadedScale;
            int state = canvas.save();
            canvas.scale(scale,scale,getWidth()/2f,getHeight()/2f);
            super.onDraw(canvas);
            canvas.restoreToCount(state);
        }
    }

    private void placePagedItem(android.widget.FrameLayout item) {
        if (grid) {
            if (gridColumn == 0) {
                gridRow = new LinearLayout(this);
                gridRow.setWeightSum(columns);
                body.addView(gridRow,new LinearLayout.LayoutParams(-1,0,1));
            }
            item.setBackground(outline(ink,4));
            item.setClipToOutline(true);
            LinearLayout.LayoutParams card = new LinearLayout.LayoutParams(0,-1,1);
            card.setMargins(dp(1),dp(1),dp(1),dp(1));
            gridRow.addView(item,card);
            gridColumn = (gridColumn+1) % columns;
        } else {
            View line = new View(this);
            line.setBackgroundColor(ink);
            item.addView(line,new android.widget.FrameLayout.LayoutParams(-1,dp(1),android.view.Gravity.BOTTOM));
            body.addView(item,new LinearLayout.LayoutParams(-1,0,1));
        }
    }

    private Cursor queryLibraryChildren(Uri children,String[] columns,android.os.CancellationSignal cancellation) {
        try {
            Cursor cursor = getContentResolver().query(children,columns,null,null,null,cancellation);
            if (cursor != null) return cursor;
        } catch (IllegalArgumentException unsupportedProjection) {
            // Some document providers only support their default projection.
        }
        return getContentResolver().query(children,null,null,null,null,cancellation);
    }

    private List<FileEntry> children(Uri tree, String id) throws Exception {
        return children(tree,id,null,null);
    }

    private List<FileEntry> children(Uri tree,String id,java.util.Set<String> seenDocuments,
                                     android.os.CancellationSignal cancellation) throws Exception {
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree,id);
        String[] columns = {"document_id","_display_name","mime_type","last_modified","_size"};
        List<FileEntry> entries = new ArrayList<>();
        try (Cursor cursor = queryLibraryChildren(children,columns,cancellation)) {
            if (cursor == null) throw new java.io.IOException("Folder unavailable");
            if (seenDocuments != null && cursor.getExtras() != null
                    && (cursor.getExtras().getBoolean(DocumentsContract.EXTRA_LOADING)
                        || cursor.getExtras().getString(DocumentsContract.EXTRA_ERROR) != null))
                throw new java.io.IOException("Folder listing incomplete");
            while (!Thread.currentThread().isInterrupted() && cursor.moveToNext()) {
                FileEntry file = new FileEntry(cursor);
                file.tree = tree;
                file.parentId = id;
                if (seenDocuments != null && file.id != null) seenDocuments.add(file.id);
                if (file.id == null || file.name == null || file.name.startsWith(".")) continue;
                if (file.folder() || format(file.name,file.mime) >= 0) entries.add(file);
                if (entries.size() > 100000) throw new java.io.IOException("Folder item limit");
            }
        }
        return entries;
    }

    private java.util.Map<String,Integer> countFolderBooks(Uri tree,String id,int[] budget) throws Exception {
        Deque<String> pending = new ArrayDeque<>();
        java.util.Set<String> visited = new java.util.HashSet<>();
        java.util.Map<String,String> parents = new java.util.LinkedHashMap<>();
        java.util.Map<String,Integer> counts = new java.util.HashMap<>();
        pending.add(id);
        counts.put(id,0);
        while (!pending.isEmpty() && !Thread.currentThread().isInterrupted()) {
            String folder = pending.removeFirst();
            if (!visited.add(folder)) continue;
            if (--budget[0] < 0) return java.util.Collections.emptyMap();
            for (FileEntry file : children(tree,folder)) {
                if (--budget[0] < 0) return java.util.Collections.emptyMap();
                if (file.folder()) {
                    if (!visited.contains(file.id) && parents.putIfAbsent(file.id,folder) == null)
                        pending.addLast(file.id);
                } else counts.merge(folder,1,Integer::sum);
            }
        }
        if (Thread.currentThread().isInterrupted()) return java.util.Collections.emptyMap();
        accumulateFolderCounts(parents,counts);
        return counts;
    }

    private void accumulateFolderCounts(java.util.Map<String,String> parents,java.util.Map<String,Integer> counts) {
        List<String> descendants = new ArrayList<>(parents.keySet());
        java.util.Collections.reverse(descendants);
        for (String folder : descendants) {
            int count = counts.getOrDefault(folder,0);
            counts.put(folder,count);
            counts.merge(parents.get(folder),count,Integer::sum);
        }
    }

    private String folderCountKey(Uri tree,String id) {
        return tree.toString()+"\n"+id;
    }

    private SharedPreferences.Editor replaceFolderCounts(Uri tree) {
        SharedPreferences.Editor editor = folderCounts.edit();
        String prefix = folderCountKey(tree,"");
        for (String key : folderCounts.getAll().keySet()) {
            if (key.startsWith(prefix)) editor.remove(key);
        }
        return editor;
    }

    private void clearFolderCounts(Uri tree) {
        folderCountsRevision++;
        replaceFolderCounts(tree).apply();
    }

    private java.util.Set<String> libraryAncestors(Uri tree,String parentId) {
        java.util.Set<String> ancestors = new java.util.LinkedHashSet<>();
        ancestors.add(parentId);
        try {
            Uri parent = DocumentsContract.buildDocumentUriUsingTree(tree,parentId);
            DocumentsContract.Path path = DocumentsContract.findDocumentPath(getContentResolver(),parent);
            if (path != null) ancestors.addAll(path.getPath());
        } catch (Exception ignored) {
            // Some document providers only expose the immediate parent through the listing.
        }
        return ancestors;
    }

    private void updateCountsAfterDelete(Uri tree,FileEntry file,java.util.Set<String> ancestors) {
        folderCountsRevision++;
        String deletedKey = folderCountKey(tree,file.id);
        int removedBooks = file.folder() ? folderCounts.getInt(deletedKey,-1) : 1;
        SharedPreferences.Editor editor = folderCounts.edit().remove(deletedKey);
        for (String id : ancestors) {
            String key = folderCountKey(tree,id);
            int previous = folderCounts.getInt(key,-1);
            if (previous < 0) continue;
            if (removedBooks < 0 || removedBooks > previous) editor.remove(key);
            else editor.putInt(key,previous-removedBooks);
        }
        editor.apply();
    }

    private String folderCountText(int count) {
        if (count < 0) return count == -1 ? "\u2026" : "\u2014";
        if (!usesRussian()) return count + (count == 1 ? " book" : " books");
        int lastDigit = count % 10;
        int lastTwo = count % 100;
        if (lastTwo >= 11 && lastTwo <= 14) return count + " книг";
        if (lastDigit == 1) return count + " книга";
        return count + (lastDigit >= 2 && lastDigit <= 4 ? " книги" : " книг");
    }

    private void fileMenu(View row, Uri uri, Uri tree, FileEntry file) {
        LinearLayout choices = new LinearLayout(this);
        choices.setOrientation(LinearLayout.VERTICAL);
        choices.setPadding(0,dp(1),0,dp(1));
        android.graphics.Rect visible = new android.graphics.Rect();
        row.getWindowVisibleDisplayFrame(visible);
        TextView renameItem = label("Rename",15);
        TextView deleteItem = label("Delete",15);
        TextView field = menuChoiceField("",() -> {});
        int width = menuWidth(visible,field,"Rename","Delete");
        int rowHeight = settingsChoiceHeight()+dp(4);
        int desiredHeight = 2*rowHeight+2*dp(1);
        int[] location = new int[2];
        row.getLocationOnScreen(location);
        int overlap = dp(5);
        int below = visible.bottom-location[1]-row.getHeight()+overlap;
        int above = location[1]-visible.top+overlap;
        boolean opensBelow = desiredHeight <= below || below >= above;
        int height = Math.min(desiredHeight,opensBelow ? below : above);
        if (height <= 0) return;
        PopupWindow popup = menuPopup(choices,width,height);
        styleMenuItem(renameItem,field);
        styleMenuItem(deleteItem,field);
        menuLine(choices,renameItem,rowHeight,() -> {
            popup.dismiss();
            renameDialog(file,name -> renameLibraryItem(uri,tree,file,name));
        });
        menuLine(choices,deleteItem,rowHeight,() -> {
            popup.dismiss();
            confirmDelete(file.folder() ? "folder" : "file",file.name,() -> deleteLibraryItem(uri,tree,file));
        });
        int offset = opensBelow ? -overlap : overlap-row.getHeight()-height;
        showMenu(popup,row,-dp(8),offset,android.view.Gravity.END,() -> {});
    }

    private void deleteLibraryItem(Uri uri,Uri tree,FileEntry file) {
        if (!pendingFileChanges.add(uri)) return;
        pauseLibraryScanForFileChange(tree);
        int request = libraryRequest;
        libraryFileWorker.execute(() -> {
            try {
                if (!DocumentsContract.deleteDocument(getContentResolver(),uri))
                    throw new java.io.IOException("Delete failed");
                java.util.Set<String> ancestors = libraryAncestors(tree,file.parentId);
                runOnUiThread(() -> {
                    pendingFileChanges.remove(uri);
                    invalidateLibraryIndex(tree);
                    updateDownloadUri(uri,null);
                    updateCountsAfterDelete(tree,file,ancestors);
                    resumeLibraryScanAfterFileChange(tree);
                    refreshAfterFileChange(tree,ancestors,request);
                });
            } catch (Exception e) {
                finishLibraryFileChangeError(uri,tree,R.string.error_delete);
            }
        });
    }

    private void renameLibraryItem(Uri uri,Uri tree,FileEntry file,String name) {
        if (name.equals(".") || name.equals("..") || name.indexOf('/') >= 0 || name.indexOf(92) >= 0
                || name.chars().anyMatch(Character::isISOControl)) {
            toastError(R.string.error_name);
            return;
        }
        String target = name + renameExtension(file);
        if (target.equals(file.name) || !pendingFileChanges.add(uri)) return;
        pauseLibraryScanForFileChange(tree);
        int request = libraryRequest;
        libraryFileWorker.execute(() -> {
            try {
                Uri siblings = DocumentsContract.buildChildDocumentsUriUsingTree(tree,file.parentId);
                try (Cursor cursor = getContentResolver().query(siblings,new String[]{"_display_name","document_id"},
                        null,null,null)) {
                    if (cursor == null) throw new java.io.IOException("Folder unavailable");
                    while (cursor.moveToNext()) {
                        if (target.equalsIgnoreCase(cursor.getString(0)) && !file.id.equals(cursor.getString(1))) {
                            finishLibraryFileChangeError(uri,tree,R.string.error_name_exists);
                            return;
                        }
                    }
                }
                Uri renamed = DocumentsContract.renameDocument(getContentResolver(),uri,target);
                if (renamed == null) throw new java.io.IOException("Rename failed");
                runOnUiThread(() -> finishLibraryRename(uri,renamed,tree,file,request));
            } catch (Exception e) {
                finishLibraryFileChangeError(uri,tree,R.string.error_rename);
            }
        });
    }

    private void finishLibraryRename(Uri uri,Uri renamed,Uri tree,FileEntry file,int request) {
        pendingFileChanges.remove(uri);
        invalidateLibraryIndex(tree);
        updateDownloadUri(uri,renamed);
        if (file.folder()) {
            folderCountsRevision++;
            String newId = DocumentsContract.getDocumentId(renamed);
            if (!newId.equals(file.id)) {
                String oldKey = folderCountKey(tree,file.id);
                int count = folderCounts.getInt(oldKey,-1);
                SharedPreferences.Editor editor = folderCounts.edit().remove(oldKey);
                if (count >= 0) editor.putInt(folderCountKey(tree,newId),count);
                editor.apply();
            }
        }
        resumeLibraryScanAfterFileChange(tree);
        refreshAfterFileChange(tree,java.util.Collections.singleton(file.parentId),request);
    }

    private void finishLibraryFileChangeError(Uri uri,Uri tree,int error) {
        runOnUiThread(() -> {
            pendingFileChanges.remove(uri);
            resumeLibraryScanAfterFileChange(tree);
            if (!isDestroyed()) toastError(error);
        });
    }

    private void refreshAfterFileChange(Uri tree,java.util.Set<String> affectedFolders,int request) {
        LibraryScreen active = libraryScreen;
        if (!isDestroyed() && active != null && (libraryRequest == request
                || (!active.searchResults && tree.equals(active.tree) && affectedFolders.contains(active.id)))) {
            active.refresh.run();
        }
    }

    private void menuLine(LinearLayout choices,TextView item,int height,Runnable action) {
        item.setOnClickListener(v -> action.run());
        choices.addView(item,new LinearLayout.LayoutParams(-1,height));
    }

    private String libraryFileName(FileEntry file) {
        String pdfArchive = ".pdf.zip";
        if (!file.folder() && file.name.length() > pdfArchive.length()
                && file.name.toLowerCase(Locale.ROOT).endsWith(pdfArchive)) {
            return file.name.substring(0,file.name.length()-pdfArchive.length());
        }
        return file.name.substring(0,file.name.length()-renameExtension(file).length());
    }

    private String renameExtension(FileEntry file) {
        if (file.folder()) return "";
        int dot = file.name.lastIndexOf('.');
        if (file.name.matches("(?i).+\\.(?:fb2|epub|txt|rtf|html?)\\.zip"))
            dot = file.name.lastIndexOf('.',dot-1);
        return dot > 0 ? file.name.substring(dot) : "";
    }

    private void renameDialog(FileEntry file, Answer answer) {
        String initial = file.name.substring(0,file.name.length()-renameExtension(file).length());
        LinearLayout section = new LinearLayout(this);
        section.setOrientation(LinearLayout.VERTICAL);
        section.addView(label(file.folder() ? "Folder name" : "File name",15));
        EditText input = styledInput("",initial,1);
        LinearLayout.LayoutParams box = new LinearLayout.LayoutParams(-1,textControlHeight(30,18));
        box.topMargin = dp(5);
        section.addView(input,box);
        legacyDialog("Rename",R.drawable.button_edit,section,input,"Save",() -> {
            String value = input.getText().toString().trim();
            if (!value.isEmpty()) answer.accept(value);
        });
    }

    private void legacyDialog(String title,int icon,View content,EditText initialInput,String positive,Runnable action) {
        android.app.Dialog dialog = new android.app.Dialog(this);
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        LinearLayout frame = new LinearLayout(this);
        frame.setOrientation(LinearLayout.VERTICAL);
        frame.setBackground(outline(ink,4));
        frame.setPadding(dp(1),dp(1),dp(1),dp(1));
        frame.setClipToOutline(true);
        LinearLayout heading = new LinearLayout(this);
        heading.setGravity(android.view.Gravity.CENTER_VERTICAL);
        strip(heading);
        if (icon != 0) {
            ImageView art = new ImageView(this);
            art.setImageResource(icon);
            art.setPadding(dp(7),dp(6),dp(7),dp(6));
            art.setColorFilter(ink);
            heading.addView(art,iconSize());
        } else heading.setPadding(dp(10),0,0,0);
        heading.addView(label(title,16));
        frame.addView(heading,new LinearLayout.LayoutParams(-1,textControlHeight(35,21)));
        divider(frame);
        LinearLayout.LayoutParams center = new LinearLayout.LayoutParams(-1,-2);
        center.setMargins(dp(10),dp(21),dp(10),dp(21));
        frame.addView(content,center);
        divider(frame);
        LinearLayout bar = new LinearLayout(this);
        bar.setPadding(dp(10),dp(10),dp(10),dp(10));
        Button accept = formButton(positive,() -> { dialog.dismiss(); action.run(); });
        Button cancel = formButton("Cancel",dialog::dismiss);
        for (Button button : new Button[]{accept,cancel}) {
            button.setGravity(android.view.Gravity.CENTER);
            button.setBackground(buttonFrame(ink,false));
            button.setStateListAnimator(null);
            LinearLayout.LayoutParams space = new LinearLayout.LayoutParams(0,textControlHeight(38,18),1);
            if (button == accept) space.rightMargin = dp(6);
            bar.addView(button,space);
        }
        frame.addView(bar);
        dialog.setContentView(frame);
        if (initialInput != null) {
            initialInput.requestFocus();
            initialInput.setSelection(initialInput.length());
        }
        android.view.Window window = dialog.getWindow();
        if (window != null) {
            window.setWindowAnimations(0);
            window.setBackgroundDrawableResource(android.R.color.transparent);
            window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            window.setSoftInputMode(initialInput == null
                    ? android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
                    : android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE
                        | android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        }
        dialog.show();
        if (window != null) window.setLayout(Math.min(dp(520),
                getResources().getDisplayMetrics().widthPixels-dp(12)),-2);
    }

    private void confirmDelete(String kind,String name,Runnable action) {
        String prefix = local("Are you sure you want to delete the "+kind);
        TextView message = label("",15);
        message.setText(prefix+" «"+name+"»?");
        legacyDialog("Confirmation",R.drawable.ic_warning,message,null,"Yes",action);
    }

    private void clearMissingDownloads(Uri tree,String revision,java.util.Map<String,?> savedDownloads,
                                       java.util.Set<String> seenDocuments,java.util.Set<String> scannedFolders) {
        List<android.os.storage.StorageVolume> volumes = getSystemService(android.os.storage.StorageManager.class)
                .getStorageVolumes();
        if (!isLibraryMounted(tree,volumes)) return;
        String rootId = DocumentsContract.getTreeDocumentId(tree);
        boolean externalStorage = "com.android.externalstorage.documents".equals(tree.getAuthority());
        java.util.Map<String,String> missing = new java.util.HashMap<>();
        for (java.util.Map.Entry<String,?> entry : savedDownloads.entrySet()) {
            if (!entry.getKey().startsWith("download:") || !(entry.getValue() instanceof String)) continue;
            Uri uri = Uri.parse((String)entry.getValue());
            if (!tree.getAuthority().equals(uri.getAuthority()) || !DocumentsContract.isTreeUri(uri)
                    || !rootId.equals(DocumentsContract.getTreeDocumentId(uri))
                    || !DocumentsContract.isDocumentUri(this,uri)) continue;
            String documentId = DocumentsContract.getDocumentId(uri);
            if (seenDocuments.contains(documentId)) continue;
            if (externalStorage) {
                // A deleted document URI can fail tree validation. Use its scanned parent instead.
                if (!missingFromScannedStorage(documentId,rootId,seenDocuments,scannedFolders)) continue;
            } else {
                try (Cursor cursor = getContentResolver().query(uri,new String[]{"document_id"},null,null,null)) {
                    if (cursor != null && cursor.moveToFirst()) continue;
                } catch (RuntimeException unavailable) {
                    continue;
                }
            }
            missing.put(entry.getKey(),uri.toString());
        }
        synchronized (downloadRecordsLock) {
            if (Thread.currentThread().isInterrupted() || !revision.equals(libraryIndexRevision(tree))) return;
            SharedPreferences.Editor changes = data.edit();
            for (java.util.Map.Entry<String,String> entry : missing.entrySet()) {
                if (entry.getValue().equals(data.getString(entry.getKey(),""))) changes.remove(entry.getKey());
            }
            changes.apply();
        }
        if (!missing.isEmpty()) runOnUiThread(this::pruneLibraryPermissions);
    }

    private static boolean missingFromScannedStorage(String documentId,String rootId,
                                                     java.util.Set<String> seenDocuments,
                                                     java.util.Set<String> scannedFolders) {
        String rootPrefix = rootId.endsWith(":") ? rootId : rootId + "/";
        if (!documentId.startsWith(rootPrefix) || documentId.length() == rootPrefix.length()) return false;
        int separator = documentId.lastIndexOf('/');
        while (separator >= rootPrefix.length()) {
            String parent = documentId.substring(0,separator);
            if (scannedFolders.contains(parent)) return true;
            if (seenDocuments.contains(parent)) return false;
            separator = documentId.lastIndexOf('/',separator-1);
        }
        return scannedFolders.contains(rootId);
    }

    private void updateDownloadUri(Uri previous, Uri replacement) {
        SharedPreferences.Editor changes = data.edit();
        for (java.util.Map.Entry<String,?> entry : data.getAll().entrySet()) {
            if (entry.getKey().startsWith("download:") && previous.toString().equals(entry.getValue())) {
                if (replacement == null) changes.remove(entry.getKey());
                else changes.putString(entry.getKey(),replacement.toString());
            }
        }
        changes.apply();
        if (replacement == null) runOnUiThread(this::pruneLibraryPermissions);
    }

    private void open(Uri uri, String mime) {
        Intent intent = new Intent(Intent.ACTION_VIEW);
        if (mime == null) intent.setData(uri);
        else {
            intent.setDataAndType(uri,mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            intent.setClipData(android.content.ClipData.newRawUri(local("Book"),uri));
        }
        try { startActivity(intent); }
        catch (android.content.ActivityNotFoundException e) { toastError(R.string.error_reader); }
    }

    private void settings() {
        screen("Settings");
        settingsVisible = true;
        ImageView gear = new ImageView(this);
        gear.setImageResource(R.drawable.ic_title_bar_preferences);
        if (darkTheme()) gear.setColorFilter(ink);
        addToolbarIcon(gear,1);
        LinearLayout section = new LinearLayout(this);
        section.setGravity(android.view.Gravity.CENTER);
        strip(section);
        chrome.addView(section,2,new LinearLayout.LayoutParams(-1,footer.getLayoutParams().height));
        int[] titles = {R.string.settings_tab_home,R.string.settings_tab_library,
                R.string.settings_tab_opds,R.string.settings_tab_view,R.string.settings_tab_about};
        TextView caption = literalLabel(localizedString(titles[settingsPage]),14);
        caption.setGravity(android.view.Gravity.CENTER);
        caption.setSingleLine(true);
        caption.setEllipsize(android.text.TextUtils.TruncateAt.END);
        ImageButton previous = iconButton(R.drawable.page_previous,
                localizedString(R.string.settings_previous_tab),() -> turnSettingsSection(-1));
        ImageButton next = iconButton(R.drawable.page_next,
                localizedString(R.string.settings_next_tab),() -> turnSettingsSection(1));
        addPageControls(section,previous,caption,next);
        divider(chrome,3);
        settingsSectionDivider = chrome.getChildAt(3);

        footer.removeAllViews();
        switch (settingsPage) {
            case SETTINGS_ABOUT:
                renderAbout();
                return;
            case 0:
                layoutSettings();
                break;
            case 1:
                toggleSetting("Automatically refresh library","autoMetadata",true);
                toggleSetting("Show book formats","showFormats",true);
                toggleSetting("Book count in folders","folderCounts",true);
                librarySortSetting();
                body.addView(new View(this),new LinearLayout.LayoutParams(-1,dp(5)));
                layoutSettings();
                bookDetailsSetting();
                break;
            case 2:
                String[] formats = {"epub","fb2","mobi","pdf","txt","djvu","doc"};
                addSettingChoice("Default book format",data.getString("format","FB2").toLowerCase(Locale.ROOT),
                        formats,index -> data.edit().putString("format",formats[index].toUpperCase(Locale.ROOT)).apply());
                body.addView(new View(this),new LinearLayout.LayoutParams(-1,dp(10)));
                layoutSettings();
                break;
            default:
                stepper("Text size","textSizePercent",textSizePercent(),50,200,10,"%");
                String[] languages = {"System default","English","Russian"};
                addSettingChoice("Language",languages[data.getInt("language",0)],languages,
                        index -> data.edit().putInt("language",index).apply());
                String[] orientations = {"System default","Portrait","Landscape"};
                addSettingChoice("Screen orientation",orientations[clamp(data.getInt("orientation",0),0,2)],
                        orientations,index -> {
                            data.edit().putInt("orientation",index).apply();
                            applyOrientation();
                        });
                String[] themes = {"System theme","Light","Dark"};
                addSettingChoice("Theme",themes[(clamp(data.getInt("theme",0),0,2)+1)%3],themes,
                        index -> data.edit().putInt("theme",(index+2)%3).apply());
                if (darkTheme()) brightnessSetting();
                toggleSetting("Full screen","fullScreen",false);
                break;
        }
        paginateForm(settingsFormPage);
    }

    private LinearLayout settingsLine(String title) {
        LinearLayout line = new LinearLayout(this);
        line.setGravity(android.view.Gravity.CENTER_VERTICAL);
        line.setPadding(dp(SETTINGS_ROW_INSET_DP),0,dp(SETTINGS_ROW_INSET_DP),0);
        line.addView(settingsCaption(title),new LinearLayout.LayoutParams(0,-2,1));
        body.addView(line,new LinearLayout.LayoutParams(-1,settingsLineHeight()));
        return line;
    }

    private int settingsLineHeight() {
        return Math.max(dp(46),Math.round(textPixels(46)));
    }

    private TextView settingsCaption(String title) {
        TextView caption = label(title,16);
        caption.setMaxLines(2);
        caption.setEllipsize(android.text.TextUtils.TruncateAt.END);
        caption.setGravity(android.view.Gravity.CENTER_VERTICAL);
        return caption;
    }

    private Button settingChoice(String value,String[] options,java.util.function.IntConsumer select) {
        Button choice = menuChoiceField(value,() -> {});
        choice.setOnClickListener(v -> showChoices(choice,options,index -> {
            select.accept(index);
            settings();
        }));
        choice.setGravity(android.view.Gravity.CENTER);
        choice.setMinWidth(0);
        choice.setMinimumWidth(0);
        return choice;
    }

    private void showChoices(TextView anchor,String[] options,java.util.function.IntConsumer select) {
        int[] location = new int[2];
        anchor.getLocationOnScreen(location);
        android.graphics.Rect visible = new android.graphics.Rect();
        chrome.getWindowVisibleDisplayFrame(visible);
        int width = menuWidth(visible,anchor,options);
        int verticalInset = dp(1);
        int optionHeight = anchor.getHeight() + dp(4);
        int desiredHeight = optionHeight*options.length+2*verticalInset;
        int start = anchor.getWidth() > width ? 0 : anchor.getWidth()-width;
        if (anchor.getTag() instanceof Integer) start += (Integer)anchor.getTag();
        start = Math.max(visible.left-location[0],Math.min(start,visible.right-location[0]-width));
        int[] rootPosition = new int[2];
        chrome.getLocationOnScreen(rootPosition);
        int bottom = Math.min(visible.bottom,rootPosition[1]+chrome.getHeight()-chrome.getPaddingBottom());
        int overlap = dp(1);
        int below = bottom-location[1]-anchor.getHeight()+overlap;
        int above = location[1]-visible.top+overlap;
        boolean opensBelow = desiredHeight <= below || below >= above;
        int height = Math.min(desiredHeight,opensBelow ? below : above);
        if (height <= 0) return;
        int offset = opensBelow ? -overlap : -anchor.getHeight()-height+overlap;
        LinearLayout rows = new LinearLayout(this);
        rows.setOrientation(LinearLayout.VERTICAL);
        rows.setPadding(0,verticalInset,0,verticalInset);
        PopupWindow popup = menuPopup(rows,width,height);
        CharSequence value = anchor.getText();
        View selectedRow = null;
        for (int i = 0; i < options.length; i++) {
            int index = i;
            TextView row = label(options[i],14);
            styleMenuItem(row,anchor);
            row.setFocusableInTouchMode(true);
            row.setOnTouchListener((view,event) -> {
                if (event.getActionMasked() == android.view.MotionEvent.ACTION_DOWN) view.requestFocus();
                return false;
            });
            if (android.text.TextUtils.equals(value,row.getText())) selectedRow = row;
            row.setOnClickListener(v -> {
                popup.dismiss();
                select.accept(index);
            });
            rows.addView(row,new LinearLayout.LayoutParams(-1,optionHeight));
        }
        anchor.setActivated(true);
        showMenu(popup,anchor,start,offset,android.view.Gravity.LEFT,() -> anchor.setActivated(false));
        View initialFocus = selectedRow != null ? selectedRow : rows.getChildAt(0);
        if (initialFocus != null) initialFocus.requestFocus();
    }

    private int menuWidth(android.graphics.Rect visible,TextView field,String... options) {
        float widest = 0;
        for (String option : options) widest = Math.max(widest,field.getPaint().measureText(local(option)));
        return Math.max(1,Math.min(visible.width()-dp(20),(int)Math.ceil(widest)+2*dp(10)));
    }

    private void styleMenuItem(TextView item,TextView field) {
        int top = dp(4)/2;
        int bottom = dp(4)-top;
        item.setTypeface(field.getTypeface());
        item.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX,field.getTextSize());
        item.setLetterSpacing(field.getLetterSpacing());
        item.setGravity(android.view.Gravity.CENTER_VERTICAL);
        item.setMaxLines(1);
        item.setEllipsize(android.text.TextUtils.TruncateAt.END);
        item.setBackground(new android.graphics.drawable.InsetDrawable(
                buttonFrame(Color.TRANSPARENT,false),dp(3),top,dp(3),bottom));
        item.setPadding(dp(10),top,dp(10),bottom);
    }

    private PopupWindow menuPopup(LinearLayout rows,int width,int height) {
        ScrollView scroll = new ScrollView(this);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.addView(rows);
        PopupWindow popup = new PopupWindow(scroll,width,height,true);
        popup.setAnimationStyle(0);
        android.graphics.drawable.GradientDrawable frame = outline(!darkTheme() ? Color.BLACK : 0xffcccccc,4);
        frame.setColor(panel);
        popup.setBackgroundDrawable(frame);
        popup.setOutsideTouchable(true);
        return popup;
    }

    private void showMenu(PopupWindow popup,View anchor,int x,int y,int gravity,Runnable onDismiss) {
        if (openMenu != null) openMenu.dismiss();
        menuRotation = getWindowManager().getDefaultDisplay().getRotation();
        openMenu = popup;
        popup.setOnDismissListener(() -> {
            if (openMenu == popup) openMenu = null;
            onDismiss.run();
        });
        popup.showAsDropDown(anchor,x,y,gravity);
    }

    @Override public void onConfigurationChanged(android.content.res.Configuration config) {
        if (openMenu != null) openMenu.dismiss();
        super.onConfigurationChanged(config);
        if (layoutAbout != null) layoutAbout.run();
    }

    private void addSettingChoice(String title,String value,String[] options,java.util.function.IntConsumer select) {
        settingsLine(title).addView(settingChoice(value,options,select),new LinearLayout.LayoutParams(-2,settingsChoiceHeight()));
    }

    private int settingsChoiceHeight() {
        return textControlHeight(30,18);
    }

    private void librarySortSetting() {
        String[] orders = {"File name","Date modified","Title","Author","Series"};
        LinearLayout line = settingsLine("Sorting");
        int[] order = {2,3,4,0,1};
        String[] options = java.util.Arrays.stream(order).mapToObj(index -> orders[index]).toArray(String[]::new);
        Button sort = settingChoice(orders[data.getInt("sort",0)],options,
                index -> data.edit().putInt("sort",order[index]).apply());
        int controlHeight = settingsChoiceHeight();
        boolean descending = data.getBoolean("descending",false);
        ImageButton direction = iconButton(descending ? R.drawable.sort_arrow_up : R.drawable.sort_arrow_down,
                descending ? "Descending" : "Ascending",() -> {
            data.edit().putBoolean("descending",!descending).apply();
            settings();
        });
        direction.setPadding(dp(6),dp(6),dp(6),dp(6));
        direction.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        direction.setBackground(buttonFrame(0xffaaaaaa,false));
        direction.setForeground(null);
        LinearLayout.LayoutParams space = new LinearLayout.LayoutParams(dp(38),controlHeight);
        space.setMarginEnd(dp(6));
        line.addView(direction,space);
        line.addView(sort,new LinearLayout.LayoutParams(-2,controlHeight));
    }

    private void bookDetailsSetting() {
        String[] modes = {"Title only","Title and author","Title and series","Title, series, and author","File name","Do not show"};
        boolean gridBooks = Boolean.TRUE.equals(settingsGridTab)
                || settingsGridTab == null && data.getBoolean("gridLibrary",data.getBoolean("grid",false));
        String fileNamesKey = gridBooks ? "filenamesGrid" : "filenames";
        String subtitleKey = gridBooks ? "subtitleGrid" : "subtitle";
        int current = data.getBoolean(fileNamesKey,false) ? 4 : data.getInt(subtitleKey,gridBooks ? 1 : 3);
        int[] order = gridBooks ? new int[]{3,1,2,0,4,5} : new int[]{3,1,2,0,4};
        String[] options = java.util.Arrays.stream(order).mapToObj(index -> modes[index]).toArray(String[]::new);
        Button details = settingChoice(modes[current],options,index -> {
            int mode = order[index];
            SharedPreferences.Editor edit = data.edit().putBoolean(fileNamesKey,mode == 4);
            if (mode != 4) edit.putInt(subtitleKey,mode);
            edit.apply();
        });
        details.setGravity(android.view.Gravity.CENTER_VERTICAL | android.view.Gravity.START);
        int inset = secondaryFieldGap();
        addChoiceRow(body,"Book details",details,true).setPadding(dp(10),inset,dp(10),inset);
    }

    private void openSettings(int page) {
        settingsPage = page;
        settingsFormPage[0] = 0;
        settingsGridTab = null;
        settings();
    }

    private static final int[] SETTINGS_ORDER = {3,0,1,2,SETTINGS_ABOUT};

    private void turnSettingsSection(int direction) {
        int current = 0;
        while (current < SETTINGS_ORDER.length-1 && SETTINGS_ORDER[current] != settingsPage) current++;
        openSettings(SETTINGS_ORDER[Math.floorMod(current+direction,SETTINGS_ORDER.length)]);
    }

    private void layoutSettings() {
        String scope = settingsPage == 0 ? "" : settingsPage == 1 ? "Library" : "Catalog";
        boolean active = data.getBoolean("grid"+scope,data.getBoolean("grid",false));
        boolean selected = settingsGridTab == null ? active : settingsGridTab;
        LinearLayout tabs = new SettingsTabs();
        String[] labels = {"List view","Grid view"};
        for (int i = 0; i < labels.length; i++) {
            boolean choice = i == 1;
            TextView tab = label(labels[i],16);
            tab.setGravity(android.view.Gravity.CENTER);
            tab.setTextAlignment(View.TEXT_ALIGNMENT_CENTER);
            tab.setPadding(0,0,0,0);
            tab.setMaxLines(2);
            tab.setEllipsize(android.text.TextUtils.TruncateAt.END);
            tab.setMinimumHeight(textControlHeight(34,21));
            tab.setFocusable(true);
            tab.setSelected(choice == selected);
            tab.setOnClickListener(v -> {
                settingsGridTab = choice;
                data.edit().putBoolean("grid"+scope,choice).apply();
                settings();
            });
            tab.setTextColor(choice == selected ? ink : inactiveColor());
            tabs.addView(tab,new LinearLayout.LayoutParams(0,-1,1));
        }
        LinearLayout.LayoutParams tabsSpace = new LinearLayout.LayoutParams(-1,-2);
        tabsSpace.bottomMargin = dp(5);
        body.addView(tabs,tabsSpace);
        String mode = selected ? "Grid" : "List";
        stepper("Rows per page","pageRows"+scope+mode,pageRowCount(scope,selected),
                selected ? GRID_DIMENSION_MIN : LIST_ROWS_MIN,
                selected ? GRID_DIMENSION_MAX : LIST_ROWS_MAX);
        if (selected) stepper("Columns per page","columns"+scope,pageColumnCount(scope),
                GRID_DIMENSION_MIN,GRID_DIMENSION_MAX);
    }

    private final class SettingsTabs extends LinearLayout {
        private final android.graphics.Path border = new android.graphics.Path();
        private final android.graphics.Paint paint = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);

        SettingsTabs() {
            super(ShelfActivity.this);
            setBaselineAligned(false);
            paint.setStyle(android.graphics.Paint.Style.STROKE);
            paint.setStrokeWidth(dp(1));
            paint.setColor(ink);
        }

        @Override protected void dispatchDraw(android.graphics.Canvas canvas) {
            super.dispatchDraw(canvas);
            if (getChildCount() < 2) return;
            float middle = getChildAt(0).getRight();
            float width = getWidth();
            int state = canvas.save();
            if (!getChildAt(0).isSelected()) {
                canvas.translate(width,0);
                canvas.scale(-1,1);
                middle = width-middle;
            }
            float top = paint.getStrokeWidth()/2f;
            float bottom = getHeight()-top;
            float radius = Math.min(dp(4),(bottom-top)/2f);
            border.rewind();
            border.moveTo(0,top);
            border.lineTo(middle-radius,top);
            border.quadTo(middle,top,middle,top+radius);
            border.lineTo(middle,bottom-radius);
            border.quadTo(middle,bottom,middle+radius,bottom);
            border.lineTo(width,bottom);
            border.moveTo(width,top);
            border.lineTo(middle+radius,top);
            border.quadTo(middle,top,middle,top+radius);
            canvas.drawPath(border,paint);
            canvas.restoreToCount(state);
        }
    }

    private void stepper(String name, String key, int value, int min, int max) {
        stepper(name,key,value,min,max,1,"");
    }

    private void stepper(String name,String key,int value,int min,int max,int step,String suffix) {
        LinearLayout line = settingsLine(name);
        line.addView(stepArrow(key,value,-step,min,max),new LinearLayout.LayoutParams(dp(36),dp(30)));
        TextView number = label(value+suffix,15);
        number.setGravity(android.view.Gravity.CENTER);
        number.setMinWidth(dp(32));
        number.setSingleLine(true);
        line.addView(number,new LinearLayout.LayoutParams(-2,-2));
        line.addView(stepArrow(key,value,step,min,max),new LinearLayout.LayoutParams(dp(36),dp(30)));
    }

    private ImageButton stepArrow(String key,int value,int direction,int min,int max) {
        boolean increase = direction > 0;
        int next = value+direction;
        ImageButton arrow = iconButton(increase ? R.drawable.page_next : R.drawable.page_previous,
                increase ? "Increase value" : "Decrease value",() -> setStep(key,next));
        if (next < min || next > max) {
            arrow.setEnabled(false);
            arrow.setColorFilter(inactiveColor());
        }
        return arrow;
    }

    private void setStep(String key,int value) {
        data.edit().putInt(key,value).apply();
        settings();
    }

    private void brightnessSetting() {
        int value = Math.max(0,Math.min(4,data.getInt("brightness",0)));
        LinearLayout line = settingsLine("Brightness");
        ImageButton less = stepArrow("brightness",value,-1,0,4);
        ImageButton more = stepArrow("brightness",value,1,0,4);
        line.addView(less,new LinearLayout.LayoutParams(dp(32),dp(30)));
        TextView number = label(Integer.toString(value),15);
        number.setGravity(android.view.Gravity.CENTER);
        line.addView(number,new LinearLayout.LayoutParams(dp(34),dp(30)));
        line.addView(more,new LinearLayout.LayoutParams(dp(32),dp(30)));
    }

    private void toggleSetting(String label,String key,boolean fallback) {
        LinearLayout line = settingsLine(label);
        CheckBox checkbox = new CheckBox(this);
        checkbox.setButtonDrawable(R.drawable.check_box_button);
        checkbox.setBackground(null);
        checkbox.setContentDescription(local(label));
        checkbox.setButtonTintList(android.content.res.ColorStateList.valueOf(ink));
        checkbox.setChecked(data.getBoolean(key,fallback));
        checkbox.setOnCheckedChangeListener((view,checked) -> {
            data.edit().putBoolean(key,checked).apply();
            if ("fullScreen".equals(key)) applySystemBars();
        });
        line.addView(checkbox,new LinearLayout.LayoutParams(dp(24),dp(30)));
        line.setOnClickListener(v -> checkbox.toggle());
    }

    private String[] localOptions(String[] options) {
        return java.util.Arrays.stream(options).map(this::local).toArray(String[]::new);
    }

    private String local(String value) {
        return usesRussian() ? RussianText.translate(value) : value;
    }

    private boolean usesRussian() {
        int language = data.getInt("language",0);
        return language == 2 || (language == 0 && "ru".equals(Locale.getDefault().getLanguage()));
    }

    private void useLayout(String scope) {
        layoutScope = scope;
        grid = data.getBoolean("grid"+scope,data.getBoolean("grid",false));
        columns = pageColumnCount(scope);
    }

    private void page(int direction) {
        if (flipPage != null) {
            flipPage.accept(direction);
            return;
        }
        View first = body.getChildAt(0);
        int page = first == null ? scroll.getHeight() : Math.max(dp(48),first.getHeight())
                * pageRowCount(layoutScope,grid);
        scroll.smoothScrollBy(0,direction * page);
    }

    @Override public boolean dispatchTouchEvent(android.view.MotionEvent event) {
        switch (event.getActionMasked()) {
            case android.view.MotionEvent.ACTION_DOWN:
                pageGesture = coverPreview == null && flipPage != null
                        && (formPager == null || formPager.pageCount > 1)
                        && event.getY() >= pageFrame.getTop() && event.getY() < pageFrame.getBottom();
                pageTouchX = event.getX();
                pageTouchY = event.getY();
                break;
            case android.view.MotionEvent.ACTION_UP:
                float x = event.getX() - pageTouchX;
                float y = event.getY() - pageTouchY;
                if (pageGesture && flipPage != null && Math.abs(x) > dp(48) && Math.abs(x) > Math.abs(y)*1.5f) {
                    android.view.MotionEvent cancel = android.view.MotionEvent.obtain(event);
                    cancel.setAction(android.view.MotionEvent.ACTION_CANCEL);
                    super.dispatchTouchEvent(cancel);
                    cancel.recycle();
                    page(x < 0 ? 1 : -1);
                    return true;
                }
                break;
            default:
                break;
        }
        return super.dispatchTouchEvent(event);
    }

    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        View focus = getCurrentFocus();
        if (flipPage == null || !hasWindowFocus() || !event.hasNoModifiers()
                || (focus != null && focus.onCheckIsTextEditor())) return super.dispatchKeyEvent(event);
        int direction;
        switch (event.getKeyCode()) {
            case KeyEvent.KEYCODE_VOLUME_UP:
            case KeyEvent.KEYCODE_PAGE_UP:
            case KeyEvent.KEYCODE_DPAD_LEFT:
                direction = -1;
                break;
            case KeyEvent.KEYCODE_VOLUME_DOWN:
            case KeyEvent.KEYCODE_PAGE_DOWN:
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                direction = 1;
                break;
            default:
                return super.dispatchKeyEvent(event);
        }
        if (event.getAction() == KeyEvent.ACTION_UP && !event.isCanceled()) page(direction);
        return true;
    }

    @Override protected void onRestart() {
        super.onRestart();
        LibraryScreen view = libraryScreen;
        if (view != null && !view.searchResults && data.getBoolean("folderCounts",true)) {
            view.refresh.run();
        }
    }

    @Override public void onBackPressed() {
        if (coverPreview != null) {
            closeCoverPreview();
            return;
        }
        if (finishConfiguration != null) {
            finishConfiguration.run();
            return;
        }
        if (listing != null) listing.cancel(true);
        cancelCatalogLoad();
        if (!back.isEmpty()) back.pop().run();
        else finish();
    }

    @Override protected void onDestroy() {
        stopLoadingDots();
        if (openMenu != null) openMenu.dismiss();
        getSystemService(android.hardware.display.DisplayManager.class).unregisterDisplayListener(menuDisplayListener);
        generation++;
        cancelCatalogLoad();
        catalogWorker.shutdown();
        libraryFileWorker.shutdown();
        unregisterReceiver(volumeReceiver);
        worker.shutdownNow();
        scanner.shutdownNow();
        metadataWorker.shutdownNow();
        sortMetadataWorker.shutdownNow();
        artwork.shutdownNow();
        super.onDestroy();
    }
}
