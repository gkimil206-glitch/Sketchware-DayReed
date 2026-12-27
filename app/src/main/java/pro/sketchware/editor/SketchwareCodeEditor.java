package pro.sketchware.editor;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.util.AttributeSet;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.content.res.AppCompatResources;

import com.besome.sketch.design.DesignActivity;
import com.bobur.androidsvg.SVG;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import a.a.a.wq;
import io.github.rosemoe.sora.lang.analysis.StyleUpdateRange;
import io.github.rosemoe.sora.lang.styling.Styles;
import io.github.rosemoe.sora.lang.styling.line.LineSideIcon;
import io.github.rosemoe.sora.text.Content;
import io.github.rosemoe.sora.widget.CodeEditor;
import mod.bobur.VectorDrawableParser;
import pro.sketchware.activities.resourceseditor.components.utils.ColorsEditorManager;
import pro.sketchware.editor.search.EditorSearchPanel;
import pro.sketchware.utility.FileUtil;
import pro.sketchware.utility.ThemeUtils;

/**
 * Code editor for Sketchware projects.
 *
 * <p>Layout of this class:
 * <ol>
 *     <li>State and constructors</li>
 *     <li>Project binding ({@link #setScId}) and search panel</li>
 *     <li>Style pipeline: draws a preview icon in the gutter for each color/drawable reference</li>
 *     <li>Color resolution</li>
 *     <li>Drawable resolution (project files first, then installed app resources)</li>
 *     <li>Icon rendering helpers</li>
 * </ol>
 *
 * <p>Threading: style updates run on sora-editor's analyzer thread, while {@link #setScId} runs on
 * the UI thread. Fields read from both threads are {@code volatile} and the icon cache is concurrent.
 */
public class SketchwareCodeEditor extends CodeEditor {

    private static final String TAG = "SketchwareCodeEditor";

    /** Matches every color and drawable reference shape this editor can preview. */
    private static final Pattern RESOURCE_PATTERN = Pattern.compile(
            "#([0-9a-fA-F]{3,8})"
                    + "|@(?:android:)?color/([a-zA-Z0-9_]+)"
                    + "|R\\.color\\.([a-zA-Z0-9_]+)"
                    + "|0x([0-9a-fA-F]{6,8})"
                    + "|\\b(?:android\\.graphics\\.)?Color\\.(BLACK|BLUE|CYAN|DKGRAY|GRAY|GREEN|LTGRAY|MAGENTA|RED|TRANSPARENT|WHITE|YELLOW)\\b"
                    + "|@(?:android:)?drawable/([a-zA-Z0-9_]+)"
                    + "|R\\.drawable\\.([a-zA-Z0-9_]+)"
                    + "|@(?:android:)?mipmap/([a-zA-Z0-9_]+)"
                    + "|R\\.mipmap\\.([a-zA-Z0-9_]+)"
    );

    /** Density folder suffixes to probe, in priority order. The empty suffix is the default folder. */
    private static final String[] DENSITY_SUFFIXES = {"-xhdpi", "-hdpi", "-mdpi", "-xxhdpi", "-xxxhdpi", ""};

    private static final int ICON_SIZE_DP = 18;
    private static final int VECTOR_SIZE_DP = 48;

    // ── 1. State ───────────────────────────────────────────────────────────────

    @Nullable private volatile String currentScId;
    @Nullable private volatile ColorsEditorManager colorsManager;
    @Nullable private EditorSearchPanel searchPanel;

    /** Shared between the UI thread and the analyzer thread, so it must be concurrent. */
    private final Map<String, Drawable> iconCache = new ConcurrentHashMap<>();

    public SketchwareCodeEditor(Context context) {
        super(context);
    }

    public SketchwareCodeEditor(Context context, AttributeSet attrs) {
        super(context, attrs);
    }

    public SketchwareCodeEditor(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
    }

    // ── 2. Project binding and search ─────────────────────────────────────────

    /**
     * Binds the editor to a project. Switching to a different project drops the icon cache, so
     * icons from the previous project are never shown, and re-runs analysis to redraw the gutter.
     */
    public void setScId(@Nullable String scId) {
        if (scId == null || scId.equals(currentScId)) {
            return;
        }
        currentScId = scId;
        DesignActivity.sc_id = scId;
        colorsManager = new ColorsEditorManager();
        iconCache.clear();
        rerunAnalysis();
    }

    @Nullable
    public String getScId() {
        return currentScId;
    }

    public void setSearchPanel(@Nullable EditorSearchPanel searchPanel) {
        this.searchPanel = searchPanel;
        if (searchPanel != null) {
            searchPanel.attachToEditor(this);
        }
    }

    @Nullable
    public EditorSearchPanel getSearchPanel() {
        return searchPanel;
    }

    @Override
    public void beginSearchMode() {
        if (searchPanel != null) {
            searchPanel.show(true);
        } else {
            super.beginSearchMode();
        }
    }

    // ── 3. Style pipeline ─────────────────────────────────────────────────────

    @Override
    public void setStyles(@Nullable Styles styles) {
        if (styles != null) {
            applyIconStyles(styles, null);
        }
        super.setStyles(styles);
    }

    @Override
    public void updateStyles(@Nullable Styles styles, @Nullable StyleUpdateRange range) {
        if (styles != null) {
            applyIconStyles(styles, range);
        }
        super.updateStyles(styles, range);
    }

    /**
     * Adds gutter icons for the whole document ({@code range == null}) or only for the changed lines.
     */
    private void applyIconStyles(@NonNull Styles styles, @Nullable StyleUpdateRange range) {
        getProps().sideIconSizeFactor = 0.9f;

        try {
            Content text = getText();
            int lineCount = text.getLineCount();

            if (range == null) {
                styles.eraseAllLineStyles();
                for (int line = 0; line < lineCount; line++) {
                    addIconForLine(line, text, styles);
                }
            } else {
                var lines = range.lineIndexIterator(lineCount);
                while (lines.hasNext()) {
                    int line = lines.nextInt();
                    if (line >= 0 && line < text.getLineCount()) {
                        styles.eraseLineStyle(line, LineSideIcon.class);
                        addIconForLine(line, text, styles);
                    }
                }
            }

            styles.finishBuilding();
        } catch (java.util.ConcurrentModificationException e) {
            // sora-editor's own analyzer mutated the Styles object at the same time.
            // Skipping this pass is safe: the next style update redraws the icons.
            Log.d(TAG, "Skipped icon pass: styles changed concurrently", e);
        }
    }

    /** Adds one preview icon for the first resolvable reference on the line. */
    private void addIconForLine(int line, @NonNull Content text, @NonNull Styles styles) {
        if (line < 0 || line >= text.getLineCount()) {
            return;
        }

        Matcher matcher = RESOURCE_PATTERN.matcher(text.getLineString(line));
        while (matcher.find()) {
            Drawable icon = resolveIcon(matcher.group());
            if (icon != null) {
                styles.addLineStyle(new LineSideIcon(line, icon));
                return;
            }
        }
    }

    @Nullable
    private Drawable resolveIcon(@NonNull String match) {
        Integer color = resolveColor(match);
        if (color != null) {
            return getColorIcon(color);
        }
        return resolveDrawable(match);
    }

    // ── 4. Color resolution ───────────────────────────────────────────────────

    /**
     * Resolves a color reference to an ARGB value.
     *
     * @return the color, or {@code null} if the reference is not a color or cannot be resolved.
     *         {@code 0} (transparent black) is a valid color and is not treated as "missing".
     */
    @Nullable
    private Integer resolveColor(@NonNull String match) {
        try {
            if (match.startsWith("#")) {
                return Color.parseColor(expandShortHex(match));
            }
            if (match.startsWith("0x")) {
                return (int) Long.parseLong(match.substring(2), 16);
            }
            if (match.startsWith("R.color.")) {
                return resolveProjectColor("@color/" + match.substring("R.color.".length()));
            }
            if (match.contains("Color.")) {
                return resolveColorConstant(match.substring(match.lastIndexOf('.') + 1));
            }
            return resolveProjectColor(match);
        } catch (IllegalArgumentException e) {
            // Color.parseColor and Long.parseLong both signal bad input this way.
            Log.d(TAG, "Unparseable color reference: " + match, e);
            return null;
        }
    }

    /** Resolves an {@code @color/...} reference against the project's colors.xml via {@link ColorsEditorManager}. */
    @Nullable
    private Integer resolveProjectColor(@NonNull String reference) {
        ColorsEditorManager manager = colorsManager;
        if (manager == null || !reference.startsWith("@color/")) {
            return null;
        }

        boolean isNight = ThemeUtils.isDarkThemeEnabled(getContext());
        String hex = manager.getColorValue(getContext(), reference, 4, isNight);
        if (hex == null || "#00000000".equals(hex)) {
            return null;
        }
        return Color.parseColor(hex);
    }

    @Nullable
    private static Integer resolveColorConstant(@NonNull String constant) {
        return switch (constant) {
            case "BLACK" -> Color.BLACK;
            case "BLUE" -> Color.BLUE;
            case "CYAN" -> Color.CYAN;
            case "DKGRAY" -> Color.DKGRAY;
            case "GRAY" -> Color.GRAY;
            case "GREEN" -> Color.GREEN;
            case "LTGRAY" -> Color.LTGRAY;
            case "MAGENTA" -> Color.MAGENTA;
            case "RED" -> Color.RED;
            case "TRANSPARENT" -> Color.TRANSPARENT;
            case "WHITE" -> Color.WHITE;
            case "YELLOW" -> Color.YELLOW;
            default -> null;
        };
    }

    /** Expands {@code #rgb} to {@code #rrggbb}. Other lengths are returned unchanged. */
    @NonNull
    private static String expandShortHex(@NonNull String hex) {
        if (hex.length() != 4) {
            return hex;
        }
        return "#" + hex.charAt(1) + hex.charAt(1)
                + hex.charAt(2) + hex.charAt(2)
                + hex.charAt(3) + hex.charAt(3);
    }

    // ── 5. Drawable resolution ────────────────────────────────────────────────

    @Nullable
    private Drawable resolveDrawable(@NonNull String match) {
        DrawableRef ref = DrawableRef.parse(match);
        if (ref == null) {
            return null;
        }

        String key = ref.cacheKey();
        Drawable cached = iconCache.get(key);
        if (cached != null) {
            return cached;
        }

        Drawable found = null;
        String scId = currentScId;
        if (scId != null && !ref.system) {
            found = loadProjectVector(scId, ref);
            if (found == null) {
                found = loadProjectRaster(scId, ref);
            }
        }
        if (found == null) {
            found = loadInstalledResource(ref);
        }

        if (found != null) {
            iconCache.put(key, found);
        }
        return found;
    }

    /** Looks for a vector drawable (XML or SVG) in the project. */
    @Nullable
    private Drawable loadProjectVector(@NonNull String scId, @NonNull DrawableRef ref) {
        String base = wq.b(scId);
        String[] candidates = {
                base + "/files/resource/drawable/" + ref.name + ".xml",
                base + "/converted-vectors/" + ref.name + ".xml",
                base + "/converted-vectors/" + ref.name + ".svg",
        };

        for (String path : candidates) {
            if (!FileUtil.isExistFile(path)) {
                continue;
            }
            try {
                String content = FileUtil.readFile(path);
                SVG svg;
                if (content.contains("<vector")) {
                    svg = SVG.getFromString(new VectorDrawableParser(content).toSvg());
                } else if (content.contains("<svg") || content.contains(":svg")) {
                    svg = SVG.getFromString(content);
                } else {
                    continue;
                }
                return renderSvg(svg, dpToPx(VECTOR_SIZE_DP));
            } catch (Exception e) {
                Log.d(TAG, "Failed to render vector drawable: " + path, e);
            }
        }
        return null;
    }

    /** Looks for a raster image (PNG or JPG) in the project's density folders. */
    @Nullable
    private Drawable loadProjectRaster(@NonNull String scId, @NonNull DrawableRef ref) {
        List<String> candidates = new ArrayList<>();
        if (ref.mipmap) {
            candidates.add(FileUtil.getExternalStorageDir()
                    + "/.sketchware/resources/icons/" + scId
                    + "/mipmaps/mipmap-xhdpi/" + ref.name + ".png");
        }

        String folder = ref.mipmap ? "mipmap" : "drawable";
        String base = wq.b(scId);
        for (String suffix : DENSITY_SUFFIXES) {
            candidates.add(base + "/files/resource/" + folder + suffix + "/" + ref.name + ".png");
        }

        for (String candidate : candidates) {
            String path = FileUtil.isExistFile(candidate)
                    ? candidate
                    : candidate.replace(".png", ".jpg");
            if (!FileUtil.isExistFile(path)) {
                continue;
            }
            Bitmap bitmap = BitmapFactory.decodeFile(path);
            if (bitmap != null) {
                return new BitmapDrawable(getResources(), bitmap);
            }
        }
        return null;
    }

    /** Looks up a drawable or mipmap compiled into the app (or the Android system). */
    @Nullable
    private Drawable loadInstalledResource(@NonNull DrawableRef ref) {
        try {
            Context context = getContext();
            String packageName = ref.system ? "android" : context.getPackageName();
            int resId = context.getResources().getIdentifier(ref.name, ref.resourceType(), packageName);
            return resId == 0 ? null : AppCompatResources.getDrawable(context, resId);
        } catch (Exception e) {
            Log.d(TAG, "Failed to load installed resource: " + ref.name, e);
            return null;
        }
    }

    // ── 6. Rendering helpers ──────────────────────────────────────────────────

    /** Draws a rounded swatch of {@code color}, with an outline if the color is light. */
    @NonNull
    private Drawable getColorIcon(int color) {
        String key = "color_" + color;
        Drawable cached = iconCache.get(key);
        if (cached != null) {
            return cached;
        }

        float density = getResources().getDisplayMetrics().density;
        int size = (int) (ICON_SIZE_DP * density);
        float radius = 4 * density;

        Bitmap bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        paint.setColor(color);
        canvas.drawRoundRect(new RectF(0, 0, size, size), radius, radius, paint);

        if (isLight(color)) {
            float inset = 0.5f * density;
            paint.setStyle(Paint.Style.STROKE);
            paint.setColor(0x33000000);
            paint.setStrokeWidth(density);
            canvas.drawRoundRect(
                    new RectF(inset, inset, size - inset, size - inset),
                    radius, radius, paint);
        }

        Drawable drawable = new BitmapDrawable(getResources(), bitmap);
        iconCache.put(key, drawable);
        return drawable;
    }

    /** Rasterizes an SVG at a square size. */
    @NonNull
    private Drawable renderSvg(@NonNull SVG svg, int sizePx) {
        svg.setDocumentWidth(sizePx);
        svg.setDocumentHeight(sizePx);
        Bitmap bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888);
        svg.renderToCanvas(new Canvas(bitmap));
        return new BitmapDrawable(getResources(), bitmap);
    }

    private int dpToPx(int dp) {
        return (int) (dp * getResources().getDisplayMetrics().density);
    }

    /** Relative luminance above 50%. Light swatches need an outline to stay visible on a light background. */
    private static boolean isLight(int color) {
        double luminance = 0.299 * Color.red(color)
                + 0.587 * Color.green(color)
                + 0.114 * Color.blue(color);
        return luminance > 127.5;
    }

    // ── Parsed drawable reference ─────────────────────────────────────────────

    /** A parsed {@code @drawable/}, {@code @android:drawable/}, {@code R.drawable.} or mipmap reference. */
    private static final class DrawableRef {

        private static final String DRAWABLE_AT = "@drawable/";
        private static final String SYSTEM_DRAWABLE_AT = "@android:drawable/";
        private static final String DRAWABLE_R = "R.drawable.";
        private static final String MIPMAP_AT = "@mipmap/";
        private static final String SYSTEM_MIPMAP_AT = "@android:mipmap/";
        private static final String MIPMAP_R = "R.mipmap.";

        final String name;
        final boolean system;
        final boolean mipmap;

        private DrawableRef(String name, boolean system, boolean mipmap) {
            this.name = name;
            this.system = system;
            this.mipmap = mipmap;
        }

        @Nullable
        static DrawableRef parse(@NonNull String match) {
            if (match.startsWith(DRAWABLE_AT)) return of(match, DRAWABLE_AT, false, false);
            if (match.startsWith(SYSTEM_DRAWABLE_AT)) return of(match, SYSTEM_DRAWABLE_AT, true, false);
            if (match.startsWith(DRAWABLE_R)) return of(match, DRAWABLE_R, false, false);
            if (match.startsWith(MIPMAP_AT)) return of(match, MIPMAP_AT, false, true);
            if (match.startsWith(SYSTEM_MIPMAP_AT)) return of(match, SYSTEM_MIPMAP_AT, true, true);
            if (match.startsWith(MIPMAP_R)) return of(match, MIPMAP_R, false, true);
            return null;
        }

        private static DrawableRef of(String match, String prefix, boolean system, boolean mipmap) {
            return new DrawableRef(match.substring(prefix.length()), system, mipmap);
        }

        String cacheKey() {
            return (system ? "sys_" : mipmap ? "mip_" : "res_") + name;
        }

        String resourceType() {
            return mipmap ? "mipmap" : "drawable";
        }
    }
}
