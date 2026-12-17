package tv.puregrid.launcher;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.FrameLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.HashMap;
import java.util.Map;

/**
 * Remote-friendly settings owned by the launcher; system settings stay one row away.
 *
 * The screen follows the home screen's language: a black backdrop with an ambient glow, thin
 * Outfit type, and frosted pills that turn white under focus. The first choice is the background
 * accent: Auto keeps sampling a colour from each app, a fixed colour keeps the glow the same
 * however the focus moves.
 */
public final class LauncherSettingsActivity extends Activity {
    /** The ten fixed accents offered after Auto, in the order they appear on screen. */
    private static final int[] ACCENT_VALUES = {
            0xFF4DAE6D, 0xFF3FC9A5, 0xFF35B6D9, 0xFF4C8DFF, 0xFF7B6CFF,
            0xFFA66BFF, 0xFFFF5E8A, 0xFFF0555B, 0xFFF28C3A, 0xFFE4B33C
    };
    private static final int[] ACCENT_NAMES = {
            R.string.accent_green, R.string.accent_mint, R.string.accent_cyan,
            R.string.accent_blue, R.string.accent_indigo, R.string.accent_violet,
            R.string.accent_pink, R.string.accent_red, R.string.accent_orange,
            R.string.accent_amber
    };
    private static final String PREF_ACCENT = "accent_color";

    private SharedPreferences choices;
    private final TextView[] columnChoices = new TextView[4];
    private final TextView[] settingsTabs = new TextView[7];
    private final View[] settingsPages = new View[7];
    private int selectedPage;
    private View lastFocusedContent;
    /** Snapshot of the preferences on entry: only a real change may restart the home screen. */
    private Map<String, ?> choicesAtStart;
    private TextView moduleCardsChoice;
    private TextView animationsChoice;
    private TextView greetingChoice;
    private TextView weatherChoice;
    private TextView snowChoice;
    private TextView snowDriftsChoice;
    private TextView snowDriftAnimationsChoice;
    private TextView snowSpeedChoice;
    private TextView snowAmountChoice;
    /** Live preview of the snowfall and its cap while the snow options are visible. */
    private View snowPreviewBox;
    private Snow snowPreview;
    private SnowView snowPreviewView;
    private View snowPreviewTile;
    private SnowView.Surface snowPreviewSurface;
    private final Handler snowPreviewHandler = new Handler(Looper.getMainLooper());
    private long snowPreviewLast;
    private boolean snowPreviewRunning;
    private final Runnable snowPreviewTick = this::advanceSnowPreview;
    private TextView hdmiOnlyChoice;
    private TextView followThemeChoice;
    private TextView clearButtonChoice;
    private TextView searchButtonChoice;
    private TextView accountButtonChoice;
    private TextView settingsSubtitle;
    private View settingsGlow;
    private ScrollView settingsScroll;
    private TextView accentSummary;
    private TextView[] accentSwatches;
    private int columns;
    private boolean animations;
    private boolean greeting;
    private boolean weather;
    /** Falling snow over the home screen; off unless the owner (or a theme) turns it on. */
    private boolean snow;
    private boolean snowDrifts;
    private boolean snowDriftAnimations;
    /** 0 slow / 1 normal / 2 fast, and 0 few / 1 medium / 2 many flakes. */
    private int snowSpeed, snowAmount;
    /** Inputs menu shows HDMI ports only: no Composite/AV rows and no Live TV. */
    private boolean hdmiOnly;
    private boolean clearButtonHidden;
    private boolean searchButtonHidden;
    private boolean accountButtonHidden;
    /** 0 means Auto; any other value is one of {@link #ACCENT_VALUES}. */
    private int fixedAccent;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        // A launcher sub-screen: MainActivity released KEEP_SCREEN_ON in its onPause, so take the
        // flag here — otherwise the system screen timeout naps the TV while the user sits in
        // settings. The flag only counts while this window is visible.
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(R.layout.activity_launcher_settings);
        choices = getSharedPreferences(Config.SETTINGS_NAME, MODE_PRIVATE);
        Config config = Config.load(this);
        choicesAtStart = new HashMap<>(choices.getAll());
        columns = config.columns;
        animations = config.animations;
        greeting = choices.getBoolean("greeting_enabled", true);
        weather = choices.getBoolean("weather_enabled", true);
        snow = choices.getBoolean("snow_enabled", config.snow);
        snowDrifts = choices.getBoolean("snow_drifts_enabled", true);
        snowDriftAnimations = choices.getBoolean("snow_drift_animations_enabled", true);
        snowSpeed = Math.max(0, Math.min(2, choices.getInt("snow_speed", 1)));
        snowAmount = Math.max(0, Math.min(2, choices.getInt("snow_amount", 1)));
        hdmiOnly = choices.getBoolean("inputs_hdmi_only", false);
        fixedAccent = choices.getInt(PREF_ACCENT, 0);
        if (accentIndex(fixedAccent) < 0) fixedAccent = 0;

        settingsGlow = findViewById(R.id.settingsGlow);
        settingsScroll = findViewById(R.id.settingsScroll);
        settingsSubtitle = findViewById(R.id.settingsSubtitle);
        accentSummary = findViewById(R.id.accentSummary);
        snowPreviewBox = findViewById(R.id.snowPreviewBox);
        buildAccentSwatches();
        buildSnowPreview();
        setupSettingsNavigation();
        getWindow().getDecorView().getViewTreeObserver().addOnGlobalFocusChangeListener(
                (oldFocus, newFocus) -> {
                    if (newFocus == null) return;
                    for (View page : settingsPages) {
                        if (isDescendant(newFocus, page)) {
                            lastFocusedContent = newFocus;
                            break;
                        }
                    }
                    // One place handles every focusable control, including ones created in code:
                    // no per-view listener to overwrite, and the scroll can anticipate the list.
                    revealFocused(newFocus);
                });

        int[] ids = {R.id.columns4, R.id.columns5, R.id.columns6, R.id.columns7};
        for (int i = 0; i < ids.length; i++) {
            final int value = i + 4;
            columnChoices[i] = findViewById(ids[i]);
            columnChoices[i].setOnClickListener(v -> {
                if (columns == value) return;
                columns = value;
                choices.edit().putInt("columns", value).apply();
                refresh();
            });
        }
        animationsChoice = findViewById(R.id.animationsChoice);
        // One switch owns all motion: on plays the full focus animation with its extras, off is
        // a still grid. Both keys are written so themes and Config keep working unchanged.
        animationsChoice.setOnClickListener(v -> {
            animations = !animations;
            choices.edit().putBoolean("animations", animations)
                    .putBoolean("advanced_effects", animations).apply();
            refresh();
        });
        greetingChoice = findViewById(R.id.greetingChoice);
        greetingChoice.setOnClickListener(v -> {
            greeting = !greeting;
            choices.edit().putBoolean("greeting_enabled", greeting).apply();
            refresh();
        });
        weatherChoice = findViewById(R.id.weatherChoice);
        weatherChoice.setOnClickListener(v -> {
            weather = !weather;
            choices.edit().putBoolean("weather_enabled", weather).apply();
            refresh();
        });
        snowChoice = findViewById(R.id.snowChoice);
        snowChoice.setOnClickListener(v -> {
            snow = !snow;
            choices.edit().putBoolean("snow_enabled", snow).apply();
            refresh();
        });
        snowDriftsChoice = findViewById(R.id.snowDriftsChoice);
        snowDriftsChoice.setOnClickListener(v -> {
            snowDrifts = !snowDrifts;
            choices.edit().putBoolean("snow_drifts_enabled", snowDrifts).apply();
            refresh();
        });
        snowDriftAnimationsChoice = findViewById(R.id.snowDriftAnimationsChoice);
        snowDriftAnimationsChoice.setOnClickListener(v -> {
            snowDriftAnimations = !snowDriftAnimations;
            choices.edit().putBoolean("snow_drift_animations_enabled", snowDriftAnimations).apply();
            refresh();
        });
        snowSpeedChoice = findViewById(R.id.snowSpeedChoice);
        snowSpeedChoice.setOnClickListener(v -> {
            snowSpeed = (snowSpeed + 1) % 3;
            choices.edit().putInt("snow_speed", snowSpeed).apply();
            refresh();
        });
        snowAmountChoice = findViewById(R.id.snowAmountChoice);
        snowAmountChoice.setOnClickListener(v -> {
            snowAmount = (snowAmount + 1) % 3;
            choices.edit().putInt("snow_amount", snowAmount).apply();
            refresh();
        });
        hdmiOnlyChoice = findViewById(R.id.hdmiOnlyChoice);
        hdmiOnlyChoice.setOnClickListener(v -> {
            hdmiOnly = !hdmiOnly;
            choices.edit().putBoolean("inputs_hdmi_only", hdmiOnly).apply();
            refresh();
        });
        followThemeChoice = findViewById(R.id.followThemeChoice);
        followThemeChoice.setOnClickListener(v -> {
            if (!hasOnTvChoices()) return;
            choices.edit().remove("columns").remove("animations").remove("advanced_effects").apply();
            Config current = Config.load(this);
            columns = current.columns;
            animations = current.animations;
            refresh();
        });
        clearButtonChoice = findViewById(R.id.clearButtonChoice);
        clearButtonHidden = choices.getBoolean("clear_button_hidden", false);
        clearButtonChoice.setOnClickListener(v -> {
            clearButtonHidden = !clearButtonHidden;
            choices.edit().putBoolean("clear_button_hidden", clearButtonHidden).apply();
            refresh();
        });
        searchButtonChoice = findViewById(R.id.searchButtonChoice);
        searchButtonHidden = choices.getBoolean("search_button_hidden", false);
        searchButtonChoice.setOnClickListener(v -> {
            searchButtonHidden = !searchButtonHidden;
            choices.edit().putBoolean("search_button_hidden", searchButtonHidden).apply();
            refresh();
        });
        accountButtonChoice = findViewById(R.id.accountButtonChoice);
        accountButtonHidden = choices.getBoolean("account_button_hidden", false);
        accountButtonChoice.setOnClickListener(v -> {
            accountButtonHidden = !accountButtonHidden;
            choices.edit().putBoolean("account_button_hidden", accountButtonHidden).apply();
            refresh();
        });
        moduleCardsChoice = findViewById(R.id.moduleCardsChoice);
        moduleCardsChoice.setOnClickListener(v ->
                startActivity(new Intent(this, ModuleCardsActivity.class)));
        findViewById(R.id.remoteChoice).setOnClickListener(v ->
                startActivity(new Intent(this, tv.puregrid.launcher.remote.RemoteSettingsActivity.class)));
        findViewById(R.id.defaultHomeChoice).setOnClickListener(v -> {
            Toast.makeText(this, R.string.home_settings_help, Toast.LENGTH_LONG).show();
            open(new Intent(Settings.ACTION_HOME_SETTINGS));
        });
        findViewById(R.id.tvSettingsChoice).setOnClickListener(v ->
                open(new Intent(Settings.ACTION_SETTINGS)));
        refresh();
    }

    private void setupSettingsNavigation() {
        int[] tabIds = {R.id.tabAppearance, R.id.tabLayout, R.id.tabMotion, R.id.tabInputs,
                R.id.tabTopBar, R.id.tabRemote, R.id.tabSystem};
        int[] pageIds = {R.id.pageAppearance, R.id.pageLayout, R.id.pageMotion, R.id.pageInputs,
                R.id.pageTopBar, R.id.pageRemote, R.id.pageSystem};
        for (int i = 0; i < tabIds.length; i++) {
            final int page = i;
            settingsTabs[i] = findViewById(tabIds[i]);
            settingsPages[i] = findViewById(pageIds[i]);
            settingsTabs[i].setOnClickListener(v -> showSettingsPage(page, true));
            settingsTabs[i].setOnFocusChangeListener((v, focused) -> {
                if (focused) showSettingsPage(page, false);
            });
            settingsTabs[i].setOnKeyListener((v, keyCode, event) -> {
                if (event.getAction() == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
                    showSettingsPage(page, true);
                    return true;
                }
                return false;
            });
        }
        showSettingsPage(0, false);
        settingsTabs[0].post(() -> {
            if (!isFinishing()) settingsTabs[0].requestFocus();
        });
    }

    private void showSettingsPage(int page, boolean focusContent) {
        selectedPage = Math.max(0, Math.min(settingsPages.length - 1, page));
        for (int i = 0; i < settingsPages.length; i++) {
            settingsPages[i].setVisibility(i == selectedPage ? View.VISIBLE : View.GONE);
            settingsTabs[i].setSelected(i == selectedPage);
        }
        if (settingsSubtitle != null) {
            settingsSubtitle.setText(pageSubtitleRes(selectedPage));
        }
        if (focusContent) {
            View content = lastFocusedContent;
            if (content == null || !isDescendant(content, settingsPages[selectedPage])
                    || !content.isFocusable()) {
                content = firstFocusable(settingsPages[selectedPage]);
            }
            if (content != null) {
                content.requestFocus();
                lastFocusedContent = content;
            }
        }
        settingsScroll.scrollTo(0, 0);
    }

    private boolean isDescendant(View child, View ancestor) {
        View current = child;
        while (current != null) {
            if (current == ancestor) return true;
            current = current.getParent() instanceof View ? (View) current.getParent() : null;
        }
        return false;
    }

    private boolean isAccentSwatch(View view) {
        if (accentSwatches == null) return false;
        for (TextView swatch : accentSwatches) if (swatch == view) return true;
        return false;
    }

    /** The swatch before this one in reading order, or null for the very first ("Auto") swatch. */
    private View accentBefore(View view) {
        if (accentSwatches == null) return null;
        for (int i = 0; i < accentSwatches.length; i++) {
            if (accentSwatches[i] == view) return i > 0 ? accentSwatches[i - 1] : null;
        }
        return null;
    }

    /** True when there is no focusable control to the left of this one in its own row. */
    private boolean isRowStart(View view) {
        ViewGroup parent = view.getParent() instanceof ViewGroup
                ? (ViewGroup) view.getParent() : null;
        if (parent instanceof LinearLayout
                && ((LinearLayout) parent).getOrientation() == LinearLayout.HORIZONTAL) {
            // A strip of swatches or column choices: walk it with LEFT/RIGHT normally.
            return firstFocusable(parent) == view;
        }
        // Ordinary vertical rows and the preview: any LEFT returns to the current tab, so the
        // focus finder cannot jump sideways to a tab that merely happens to be at the same height.
        return true;
    }

    /** Disabled rows stay visible but must be skipped by remote navigation. */
    private boolean reachable(View view) {
        return view.getVisibility() == View.VISIBLE && view.isEnabled() && view.isFocusable();
    }

    private View lastFocusable(View view) {
        if (view.getVisibility() != View.VISIBLE) return null;
        View result = reachable(view) ? view : null;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = group.getChildCount() - 1; i >= 0; i--) {
                View child = lastFocusable(group.getChildAt(i));
                if (child != null) return child;
            }
        }
        return result;
    }

    private View firstFocusable(View view) {
        if (view.getVisibility() != View.VISIBLE) return null;
        if (reachable(view)) return view;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                View child = firstFocusable(group.getChildAt(i));
                if (child != null) return child;
            }
        }
        return null;
    }

    /** Builds the Auto swatch plus the ten fixed colours, all keyboard- and remote-navigable. */
    private void buildAccentSwatches() {
        LinearLayout row = findViewById(R.id.accentRow);
        accentSwatches = new TextView[ACCENT_VALUES.length + 1];
        row.setOrientation(LinearLayout.VERTICAL);
        int size = dp(46);
        int gap = dp(10);
        for (int i = 0; i < accentSwatches.length; i++) {
            int rowIndex = i / 5;
            if (rowIndex >= row.getChildCount()) {
                LinearLayout swatchRow = new LinearLayout(this);
                swatchRow.setOrientation(LinearLayout.HORIZONTAL);
                swatchRow.setClipChildren(false);
                swatchRow.setClipToPadding(false);
                row.addView(swatchRow, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            }
            LinearLayout swatchRow = (LinearLayout) row.getChildAt(rowIndex);
            final int index = i;
            TextView swatch = new TextView(this);
            swatch.setGravity(Gravity.CENTER);
            swatch.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
            swatch.setTypeface(getResources().getFont(R.font.outfit_medium));
            swatch.setFocusable(true);
            swatch.setClickable(true);
            swatch.setTag(accentValue(index));
            swatch.setContentDescription(accentLabel(accentValue(index)));
            swatch.setOnFocusChangeListener((v, focused) -> {
                v.setBackground(swatchBackground(accentValue(index), focused,
                        fixedAccent == accentValue(index)));
                v.animate().scaleX(focused ? 1.05f : 1f).scaleY(focused ? 1.05f : 1f)
                        .setDuration(120).start();
                if (focused) revealFocused(v);
            });
            swatch.setOnClickListener(v -> {
                fixedAccent = accentValue(index);
                choices.edit().putInt(PREF_ACCENT, fixedAccent).apply();
                refresh();
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(size, size);
            if (i % 5 > 0) lp.setMarginStart(gap);
            if (rowIndex > 0) lp.topMargin = gap;
            swatchRow.addView(swatch, lp);
            accentSwatches[i] = swatch;
        }
    }

    private void refresh() {
        for (int i = 0; i < columnChoices.length; i++) {
            columnChoices[i].setSelected(columns == i + 4);
        }
        animationsChoice.setText(getString(R.string.animations_state,
                getString(animations ? R.string.on : R.string.off)));
        animationsChoice.setSelected(animations);
        greetingChoice.setText(getString(R.string.greeting_state,
                getString(greeting ? R.string.on : R.string.off)));
        greetingChoice.setSelected(greeting);
        weatherChoice.setText(getString(R.string.weather_state,
                getString(weather ? R.string.on : R.string.off)));
        weatherChoice.setSelected(weather);
        snowChoice.setText(getString(R.string.snow_state,
                getString(snow ? R.string.on : R.string.off)));
        snowChoice.setSelected(snow);
        snowDriftsChoice.setText(getString(R.string.snow_drifts_state,
                getString(snowDrifts ? R.string.on : R.string.off)));
        snowDriftsChoice.setSelected(snowDrifts);
        snowDriftAnimationsChoice.setText(getString(R.string.snow_drift_animations_state,
                getString(snowDriftAnimations ? R.string.on : R.string.off)));
        snowDriftAnimationsChoice.setSelected(snowDriftAnimations);
        snowDriftsChoice.setEnabled(snow);
        snowDriftsChoice.setAlpha(snow ? 1f : 0.42f);
        snowDriftAnimationsChoice.setEnabled(snow && snowDrifts);
        snowDriftAnimationsChoice.setAlpha(snow && snowDrifts ? 1f : 0.42f);
        snowSpeedChoice.setEnabled(snow);
        snowSpeedChoice.setAlpha(snow ? 1f : 0.42f);
        snowAmountChoice.setEnabled(snow);
        snowAmountChoice.setAlpha(snow ? 1f : 0.42f);
        snowSpeedChoice.setText(getString(R.string.snow_speed_state,
                getString(new int[]{R.string.snow_slow, R.string.snow_normal, R.string.snow_fast}[snowSpeed])));
        snowSpeedChoice.setSelected(snow && snowSpeed > 0);
        snowAmountChoice.setText(getString(R.string.snow_amount_state,
                getString(new int[]{R.string.snow_few, R.string.snow_medium, R.string.snow_many}[snowAmount])));
        snowAmountChoice.setSelected(snow && snowAmount > 0);
        if (snowPreviewBox != null) snowPreviewBox.setVisibility(View.VISIBLE);
        applySnowPreview();
        hdmiOnlyChoice.setText(getString(R.string.hdmi_only_state,
                getString(hdmiOnly ? R.string.on : R.string.off)));
        hdmiOnlyChoice.setSelected(hdmiOnly);
        followThemeChoice.setSelected(!hasOnTvChoices());
        clearButtonChoice.setText(getString(R.string.clear_button_state,
                getString(clearButtonHidden ? R.string.on : R.string.off)));
        clearButtonChoice.setSelected(clearButtonHidden);
        searchButtonChoice.setText(getString(R.string.search_button_state,
                getString(searchButtonHidden ? R.string.on : R.string.off)));
        searchButtonChoice.setSelected(searchButtonHidden);
        accountButtonChoice.setText(getString(R.string.account_button_state,
                getString(accountButtonHidden ? R.string.on : R.string.off)));
        accountButtonChoice.setSelected(accountButtonHidden);
        refreshAccent();
    }

    /** Repaints the swatches, the summary line and the glow behind the whole screen. */
    private void refreshAccent() {
        if (accentSwatches == null) return;
        for (int i = 0; i < accentSwatches.length; i++) {
            int value = accentValue(i);
            TextView swatch = accentSwatches[i];
            boolean selected = fixedAccent == value;
            swatch.setSelected(selected);
            swatch.setText(i == 0 ? getString(R.string.accent_auto_short)
                    : selected ? "\u2713" : "");
            swatch.setTextColor(i == 0 || !isLight(value) ? Color.WHITE : 0xFF101419);
            swatch.setBackground(swatchBackground(value, swatch.hasFocus(), selected));
        }
        int preview = fixedAccent == 0 ? 0xFF6E8BB8 : fixedAccent;
        settingsGlow.setBackground(screenGlow(preview));
        accentSummary.setText(fixedAccent == 0
                ? getString(R.string.accent_follows_app)
                : getString(R.string.accent_fixed, accentLabel(fixedAccent)));
    }

    /**
     * Builds the small live preview: one card holding snow and a full snowfall over it. It is only
     * ticked while this screen is visible and the snowfall is switched on.
     */
    private void buildSnowPreview() {
        if (!(snowPreviewBox instanceof FrameLayout)) return;
        FrameLayout box = (FrameLayout) snowPreviewBox;
        // Purely visual: the preview must stay visible while snow options change, but stopping the
        // remote on a picture is pointless. The last snow button remains the end of the list.
        box.setFocusable(false);
        box.setClickable(false);
        snowPreview = new Snow(1, 64);
        snowPreviewTile = new View(this);
        GradientDrawable tile = new GradientDrawable();
        tile.setColor(0xFF2A3542);
        tile.setCornerRadius(dp(16));
        snowPreviewTile.setBackground(tile);
        FrameLayout.LayoutParams tileLp = new FrameLayout.LayoutParams(dp(260), dp(64),
                Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        tileLp.topMargin = dp(58);
        box.addView(snowPreviewTile, tileLp);
        snowPreviewView = new SnowView(this, snowPreview, SnowView.BAND_FRONT);
        box.addView(snowPreviewView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        snowPreviewView.setSurfaceSource(out -> {
            if (snowPreviewTile.getWidth() <= 0) return;
            SnowView.Surface s = snowPreviewSurface;
            if (s == null) {
                s = new SnowView.Surface();
                s.seed = 0x5EED;
                s.amount = 0.5f;      // start with some snow already lying, so the cap is visible
                snowPreviewSurface = s;
            }
            s.left = snowPreviewTile.getLeft();
            s.top = snowPreviewTile.getTop();
            s.right = snowPreviewTile.getRight();
            s.bottom = snowPreviewTile.getBottom();
            s.radius = dp(16);
            out.add(s);
        });
    }

    private void applySnowPreview() {
        if (snowPreview == null) return;
        // The preview is a permanent part of the Motion page. Falling snow switches it between
        // its inactive (static cap, no ticking) and live states; the frame itself never goes away,
        // and changing a slider never wipes the cap that is already lying on the sample tile.
        snowPreviewView.setVisibility(View.VISIBLE);
        snowPreviewView.setFlakesEnabled(snow);
        snowPreviewView.setDriftsEnabled(snowDrifts);
        snowPreviewView.setDriftAnimationsEnabled(snow && snowDrifts && snowDriftAnimations);
        if (snow) startSnowPreview();
        else stopSnowPreview();
        snowPreviewView.requestSurfaceRefresh();
        int[] flakes = {10, 18, 28};
        snowPreview.setCount(flakes[Math.max(0, Math.min(2, snowAmount))]);
        snowPreview.setSpeed(new float[]{0.6f, 1f, 1.5f}[Math.max(0, Math.min(2, snowSpeed))]);
    }

    private void startSnowPreview() {
        if (snowPreview == null || snowPreviewRunning) return;
        snowPreviewRunning = true;
        snowPreviewLast = 0L;
        snowPreviewHandler.removeCallbacks(snowPreviewTick);
        snowPreviewHandler.post(snowPreviewTick);
    }

    private void stopSnowPreview() {
        snowPreviewRunning = false;
        snowPreviewLast = 0L;
        snowPreviewHandler.removeCallbacks(snowPreviewTick);
    }

    private void advanceSnowPreview() {
        if (!snowPreviewRunning || !snow) return;
        long now = SystemClock.uptimeMillis();
        float dt = snowPreviewLast == 0L ? 0f : (now - snowPreviewLast) / 1000f;
        snowPreviewLast = now;
        float density = getResources().getDisplayMetrics().density;
        float wind = (float) Math.sin(now / 9000.0) * 8f * density;
        snowPreview.step(dt, wind);
        if (snowPreviewView != null) snowPreviewView.invalidate();
        snowPreviewHandler.postDelayed(snowPreviewTick, 33);
    }

    private Drawable swatchBackground(int value, boolean focused, boolean selected) {
        GradientDrawable shape = new GradientDrawable();
        shape.setShape(GradientDrawable.OVAL);
        if (value == 0) {
            // Auto: a small spectrum, so it reads as "whatever the app brings".
            shape.setGradientType(GradientDrawable.LINEAR_GRADIENT);
            shape.setOrientation(GradientDrawable.Orientation.LEFT_RIGHT);
            shape.setColors(new int[]{0xFF4C8DFF, 0xFFA66BFF, 0xFF4DAE6D});
        } else {
            shape.setColor(value);
        }
        shape.setStroke(focused ? dp(3) : selected ? dp(2) : dp(1),
                focused ? 0xFFFFFFFF : selected ? 0xE6FFFFFF : 0x33FFFFFF);
        return shape;
    }

    /** One soft radial wash in the top-left corner, like the home screen's ambient glow. */
    private Drawable screenGlow(int color) {
        GradientDrawable glow = new GradientDrawable();
        glow.setShape(GradientDrawable.RECTANGLE);
        glow.setGradientType(GradientDrawable.RADIAL_GRADIENT);
        glow.setGradientCenter(0.18f, 0.04f);
        glow.setGradientRadius(getResources().getDisplayMetrics().widthPixels * 0.9f);
        int rgb = color & 0x00FFFFFF;
        glow.setColors(new int[]{rgb | 0x66000000, rgb | 0x1A000000, 0x00000000});
        return glow;
    }

    private int accentValue(int index) {
        return index == 0 ? 0 : ACCENT_VALUES[index - 1];
    }

    /** Position of a fixed colour in the swatch row, or -1 when it is not one of the ten. */
    private int accentIndex(int value) {
        if (value == 0) return 0;
        for (int i = 0; i < ACCENT_VALUES.length; i++) {
            if (ACCENT_VALUES[i] == value) return i + 1;
        }
        return -1;
    }

    private String accentLabel(int value) {
        int index = value == 0 ? -1 : accentIndex(value) - 1;
        return index < 0 || index >= ACCENT_NAMES.length
                ? getString(R.string.accent_auto) : getString(ACCENT_NAMES[index]);
    }

    /** True for the pale accents whose check mark needs ink instead of white.
     *  Package-visible so the JVM tests exercise the same threshold the launcher runs. */
    static boolean isLight(int color) {
        int r = (color >> 16) & 0xFF;
        int g = (color >> 8) & 0xFF;
        int b = color & 0xFF;
        return (r * 299 + g * 587 + b * 114) / 1000 > 168;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    /**
     * Centres the focused row instead of waiting until it touches the screen edge. Centring while
     * the focus is still on the penultimate visible row already reveals what comes next, which is
     * how a remote list should behave. The last row simply clamps to the end of the content.
     */
    private void revealFocused(final View view) {
        if (settingsScroll == null || view == null || !isDescendant(view, settingsScroll)) return;
        settingsScroll.post(() -> {
            if (isFinishing() || !view.isAttachedToWindow()) return;
            View child = settingsScroll.getChildAt(0);
            if (child == null) return;
            int[] at = new int[2], scrollAt = new int[2];
            view.getLocationInWindow(at);
            settingsScroll.getLocationInWindow(scrollAt);
            int top = at[1] - scrollAt[1] + settingsScroll.getScrollY();
            int centre = top - (settingsScroll.getHeight() - view.getHeight()) / 2;
            int max = Math.max(0, child.getHeight() - settingsScroll.getHeight());
            settingsScroll.smoothScrollTo(0, Math.max(0, Math.min(centre, max)));
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        tv.puregrid.launcher.remote.RemoteCommandController.get().attach(this);
        if (snow) startSnowPreview();
    }

    @Override
    protected void onPause() {
        stopSnowPreview();
        tv.puregrid.launcher.remote.RemoteCommandController.get().detach(this);
        super.onPause();
    }

    @Override
    public void finish() {
        // Compare what actually reached the preferences, not how many times the rows were redrawn:
        // opening the screen and pressing Back must leave MainActivity where it was.
        boolean changed = choicesAtStart == null || !choicesAtStart.equals(choices.getAll());
        setResult(changed ? RESULT_OK : RESULT_CANCELED);
        super.finish();
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            finish();
            return true;
        }
        // Handle the edges of the list here, once, instead of hanging key listeners on every row.
        // A view listener can be overwritten or miss a dynamically added control; the activity
        // always sees the key and the current focus.
        View focused = getCurrentFocus();
        View page = settingsPages[selectedPage];
        // The accent swatches are one grid split across two rows. Its own LEFT walk must cover
        // both rows: from the first swatch of the second row the platform focus finder jumped
        // straight to the tab strip instead of back to the last swatch of the first row.
        if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT && focused != null && isAccentSwatch(focused)) {
            View previous = accentBefore(focused);
            (previous != null ? previous : settingsTabs[selectedPage]).requestFocus();
            return true;
        }
        if (focused != null && isDescendant(focused, page)) {
            if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN && focused == lastFocusable(page)) {
                // One more DOWN at the very last row must not fall through to the tab strip.
                return true;
            }
            if (keyCode == KeyEvent.KEYCODE_DPAD_UP && focused == firstFocusable(page)) {
                // Same at the top: UP must stop on the first row, not jump into the tabs.
                return true;
            }
            if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT && isRowStart(focused)) {
                settingsTabs[selectedPage].requestFocus();
                return true;
            }
        }
        return super.onKeyDown(keyCode, event);
    }

    private int pageSubtitleRes(int page) {
        switch (page) {
            case 0: return R.string.settings_subtitle_accent;
            case 1: return R.string.settings_subtitle_layout;
            case 2: return R.string.settings_subtitle_motion;
            case 3: return R.string.settings_subtitle_inputs;
            case 4: return R.string.settings_subtitle_top_bar;
            case 5: return R.string.settings_subtitle_phone_remote;
            case 6: return R.string.settings_subtitle_theme_system;
            default: return R.string.settings_subtitle;
        }
    }

    private boolean hasOnTvChoices() {
        return choices.contains("columns") || choices.contains("animations")
                || choices.contains("advanced_effects");
    }

    private void open(Intent intent) {
        try {
            startActivity(intent);
        } catch (ActivityNotFoundException | SecurityException e) {
            Toast.makeText(this, R.string.not_available, Toast.LENGTH_LONG).show();
        }
    }
}
