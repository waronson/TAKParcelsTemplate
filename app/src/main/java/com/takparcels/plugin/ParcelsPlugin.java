package com.takparcels.plugin;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.KeyEvent;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.atak.plugins.impl.PluginContextProvider;
import com.atak.plugins.impl.PluginLayoutInflater;

import com.atakmap.android.maps.MapEvent;
import com.atakmap.android.maps.MapEventDispatcher;
import com.atakmap.android.maps.MapGroup;
import com.atakmap.android.maps.MapItem;
import com.atakmap.android.maps.MapView;
import com.atakmap.coremap.maps.coords.GeoBounds;
import com.atakmap.coremap.maps.coords.GeoPoint;

import com.takparcels.plugin.config.RegionConfig;
import com.takparcels.plugin.data.EnrichmentService;
import com.takparcels.plugin.data.ParcelFactory;
import com.takparcels.plugin.data.ParcelSource;
import com.takparcels.plugin.data.Sources;
import com.takparcels.plugin.model.ParcelRecord;
import com.takparcels.plugin.overlay.ParcelMapOverlay;

import gov.tak.api.plugin.IPlugin;
import gov.tak.api.plugin.IServiceController;
import gov.tak.api.ui.IHostUIService;
import gov.tak.api.ui.Pane;
import gov.tak.api.ui.PaneBuilder;
import gov.tak.api.ui.ToolbarItem;
import gov.tak.api.ui.ToolbarItemAdapter;
import gov.tak.platform.marshal.MarshalManager;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Parcels plugin: draws property parcel boundaries for the current map view, searches the
 * region by owner / address / parcel id, and shows a details card when a parcel is tapped.
 * Everything region-specific (data source, field names, labels, lookups, extra layers) comes
 * from assets/region.json via {@link RegionConfig}; data comes from a {@link ParcelSource}.
 */
public class ParcelsPlugin implements IPlugin {

    private static final String TAG = "ParcelsPlugin";

    private final IServiceController serviceController;
    private Context pluginContext;
    private IHostUIService uiService;
    private ToolbarItem toolbarItem;
    private Pane pluginPane;
    private Pane detailPane;

    private ParcelMapOverlay mapOverlay;
    private RegionConfig cfg;
    private ParcelSource source;
    private String configError;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    // Recreated in onStart(); onStop() shuts it down. Not final because a plugin can be
    // stopped and started again, and a terminated executor rejects new tasks (crash).
    private ExecutorService executor = Executors.newSingleThreadExecutor();

    // UI references
    private TextView txtStatus;
    private TextView txtSectionHeader;
    private LinearLayout layoutParcelList;
    private EditText editSearch;
    private Button btnSearch;
    private Button btnLoad;
    private Button btnClear;

    // Loaded parcels, keyed by the map-item base id (SBL without whitespace) for tap lookup.
    private final List<ParcelRecord> loadedParcels = new ArrayList<>();
    private final Map<String, ParcelRecord> parcelsByKey = new HashMap<>();

    private MapEventDispatcher.MapEventDispatchListener tapListener;
    private ParcelCotDetailHandler cotDetailHandler;
    private boolean loading = false;
    private String listHeader = "Parcels";

    public ParcelsPlugin(IServiceController serviceController) {
        this.serviceController = serviceController;

        final PluginContextProvider ctxProvider = serviceController
                .getService(PluginContextProvider.class);
        if (ctxProvider != null) {
            pluginContext = ctxProvider.getPluginContext();
            pluginContext.setTheme(R.style.ATAKPluginTheme);
        }

        uiService = serviceController.getService(IHostUIService.class);

        try {
            cfg = RegionConfig.load(pluginContext);
            source = Sources.create(cfg);
        } catch (Exception e) {
            configError = "region.json is missing or invalid: " + e.getMessage();
            Log.e(TAG, configError, e);
        }

        // Toolbar icon: a simple deed/plot glyph (white, tinted by ATAK).
        Bitmap iconBitmap = buildToolbarIcon();
        android.graphics.drawable.BitmapDrawable bitmapDrawable =
                new android.graphics.drawable.BitmapDrawable(
                        pluginContext.getResources(), iconBitmap);

        toolbarItem = new ToolbarItem.Builder(
                pluginContext.getString(R.string.app_name),
                MarshalManager.marshal(
                        bitmapDrawable,
                        android.graphics.drawable.Drawable.class,
                        gov.tak.api.commons.graphics.Bitmap.class))
                .setListener(new ToolbarItemAdapter() {
                    @Override
                    public void onClick(ToolbarItem item) {
                        showPane();
                    }
                })
                .setIdentifier(pluginContext.getPackageName())
                .build();
    }

    private Bitmap buildToolbarIcon() {
        int size = 256;
        Bitmap bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(0xFFFFFFFF);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(16);
        // Outer plot boundary
        Path plot = new Path();
        plot.moveTo(40, 60);
        plot.lineTo(200, 40);
        plot.lineTo(220, 200);
        plot.lineTo(60, 220);
        plot.close();
        c.drawPath(plot, p);
        // Interior lot-division line
        c.drawLine(130, 50, 145, 210, p);
        // Center dot
        p.setStyle(Paint.Style.FILL);
        c.drawCircle(128, 128, 20, p);
        return bmp;
    }

    @Override
    public void onStart() {
        if (uiService == null) return;
        uiService.addToolbarItem(toolbarItem);

        // A prior onStop() shut the executor down; a terminated executor rejects new tasks.
        if (executor == null || executor.isShutdown()) {
            executor = Executors.newSingleThreadExecutor();
        }

        if (cfg == null) return;   // bad region.json: the pane explains, nothing else runs

        MapView mapView = MapView.getMapView();
        if (mapView != null) {
            mapOverlay = new ParcelMapOverlay(mapView, cfg);
            registerTapListener(mapView);
        }

        // Register the CoT detail handler so shared parcels carry their id across the wire
        // (plain meta strings don't serialize into CoT).
        try {
            if (cotDetailHandler == null) {
                cotDetailHandler = new ParcelCotDetailHandler(cfg.id,
                        (item, id, zone) -> {
                            final String uid = item != null ? item.getUID() : null;
                            mainHandler.post(() -> promptSharedParcel(uid, id, zone));
                        });
            }
            com.atakmap.android.cot.detail.CotDetailManager.getInstance()
                    .registerHandler(cotDetailHandler);
        } catch (Throwable t) {
            Log.d(TAG, "CoT detail handler register failed: " + t.getMessage());
        }

        // Source setup in the background: newest-service discovery for live layers, opening the
        // offline file for local data.
        final ParcelSource src = source;
        submit(src::init);

        Log.d(TAG, "Parcels plugin started for " + cfg.name);
    }

    @Override
    public void onStop() {
        if (uiService == null) return;
        uiService.removeToolbarItem(toolbarItem);

        MapView mapView = MapView.getMapView();
        if (mapView != null && tapListener != null) {
            mapView.getMapEventDispatcher().removeMapEventListener(
                    MapEvent.ITEM_CLICK, tapListener);
        }
        if (mapOverlay != null) {
            mapOverlay.dispose();
        }
        if (cotDetailHandler != null) {
            try {
                com.atakmap.android.cot.detail.CotDetailManager.getInstance()
                        .unregisterHandler(cotDetailHandler);
            } catch (Throwable t) {
                Log.d(TAG, "CoT detail handler unregister failed: " + t.getMessage());
            }
        }
        executor.shutdownNow();
        if (source != null) source.close();
        Log.d(TAG, "Parcels plugin stopped");
    }

    /**
     * Submits a background task, safely. If the executor was shut down (plugin stopped) or a
     * late UI event fires between stop and start, we recreate it rather than let the framework
     * throw RejectedExecutionException.
     */
    private void submit(Runnable task) {
        try {
            if (executor == null || executor.isShutdown()) {
                executor = Executors.newSingleThreadExecutor();
            }
            executor.execute(task);
        } catch (java.util.concurrent.RejectedExecutionException e) {
            Log.d(TAG, "task rejected (plugin stopping): " + e.getMessage());
        }
    }

    // ---- Map tap -> detail pane -------------------------------------------------------------

    private void registerTapListener(MapView mapView) {
        tapListener = new MapEventDispatcher.MapEventDispatchListener() {
            @Override
            public void onMapEvent(MapEvent event) {
                MapItem item = event.getItem();
                if (item == null) return;

                // 1) Our own overlay items → open the card from the loaded record.
                if (mapOverlay != null && mapOverlay.owns(item)) {
                    ParcelRecord rec = lookupByItem(item);
                    if (rec != null) mainHandler.post(() -> showDetailPane(rec));
                    return;
                }

                // 2) A shared parcel marker carrying this region's id tag → re-query the source
                //    and open the full card. This is what makes a shared marker "open in the
                //    plugin" for recipients who have it installed.
                String id = item.getMetaString(SHARE_ID_KEY, null);
                String region = item.getMetaString(SHARE_REGION_KEY, cfg.id);
                if (id != null && cfg.id.equals(region)) {
                    openSharedParcel(id, item.getMetaString(SHARE_ZONE_KEY, null));
                }
            }
        };
        mapView.getMapEventDispatcher().addMapEventListener(
                MapEvent.ITEM_CLICK, tapListener);
    }

    /** Resolve the tapped map item back to its ParcelRecord via the shared base key. */
    private ParcelRecord lookupByItem(MapItem item) {
        String uid = item.getUID();
        if (uid == null) return null;
        String key = uid;
        if (uid.startsWith(ParcelMapOverlay.LINE_PREFIX)) key = uid.substring(ParcelMapOverlay.LINE_PREFIX.length());
        else if (uid.startsWith(ParcelMapOverlay.UID_PREFIX)) key = uid.substring(ParcelMapOverlay.UID_PREFIX.length());
        return parcelsByKey.get(key);
    }

    // ---- Panes ------------------------------------------------------------------------------

    private void showPane() {
        if (detailPane != null && uiService.isPaneVisible(detailPane)) {
            uiService.closePane(detailPane);
        }
        if (pluginPane == null) {
            View layout = PluginLayoutInflater.inflate(pluginContext, R.layout.main_layout, null);
            // Allow descendant EditText to take touch focus so the soft keyboard can open.
            layout.setFocusableInTouchMode(true);
            initUI(layout);
            pluginPane = new PaneBuilder(layout)
                    .setMetaValue(Pane.RELATIVE_LOCATION, Pane.Location.Default)
                    .setMetaValue(Pane.PREFERRED_WIDTH_RATIO, 0.4D)
                    .setMetaValue(Pane.PREFERRED_HEIGHT_RATIO, 0.5D)
                    .build();
        }
        if (!uiService.isPaneVisible(pluginPane)) {
            uiService.showPane(pluginPane, null);
        }
        refreshList();
    }

    private void initUI(View layout) {
        txtStatus = layout.findViewById(R.id.txt_status);
        txtSectionHeader = layout.findViewById(R.id.txt_section_header);
        layoutParcelList = layout.findViewById(R.id.layout_parcel_list);
        editSearch = layout.findViewById(R.id.edit_search);
        btnSearch = layout.findViewById(R.id.btn_search);
        TextView subtitle = layout.findViewById(R.id.txt_subtitle);
        if (subtitle != null) subtitle.setText(cfg != null ? cfg.subtitle : "");
        btnLoad = layout.findViewById(R.id.btn_load);
        btnClear = layout.findViewById(R.id.btn_clear);

        btnSearch.setOnClickListener(v -> runSearch());

        // ATAK plugin panes don't reliably hand focus to an EditText, so the soft keyboard
        // won't appear on tap by default. Explicitly grab focus and force the IME open when
        // the field is tapped or gains focus.
        editSearch.setFocusable(true);
        editSearch.setFocusableInTouchMode(true);
        // The plugin theme (Theme.Holo based) lacks the default text insertion-handle
        // drawable, so Android's Editor NPEs when it tries to draw the cursor teardrop on
        // touch. Supply non-null handle drawables in code too (belt-and-suspenders with the
        // XML attrs) so the framework never dereferences a null handle.
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            try {
                android.graphics.drawable.Drawable h = pluginContext.getResources()
                        .getDrawable(R.drawable.search_text_handle, pluginContext.getTheme());
                if (h != null) {
                    editSearch.setTextSelectHandle(h);
                    editSearch.setTextSelectHandleLeft(h);
                    editSearch.setTextSelectHandleRight(h);
                }
            } catch (Throwable t) {
                Log.d(TAG, "could not set select handles: " + t.getMessage());
            }
        }
        editSearch.setOnClickListener(v -> showKeyboardOn(editSearch));
        editSearch.setOnFocusChangeListener((v, hasFocus) -> {
            if (hasFocus) showKeyboardOn(editSearch);
        });

        editSearch.setOnEditorActionListener((tv, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEARCH
                    || (event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER
                        && event.getAction() == KeyEvent.ACTION_DOWN)) {
                runSearch();
                return true;
            }
            return false;
        });
        btnLoad.setOnClickListener(v -> loadParcelsInView());
        btnClear.setOnClickListener(v -> clearAll());
        setStatus(idleStatus());
    }

    private String idleStatus() {
        if (cfg == null) return configError;
        return "No parcels loaded. Pan to " + cfg.shortName + " and tap “Load Parcels in View.”";
    }

    /** True (and explains in the status line) when the plugin cannot query. */
    private boolean notReady() {
        if (cfg == null || source == null) {
            setStatus(configError);
            return true;
        }
        return false;
    }

    // ---- Search (region-wide, by owner / address / parcel id) --------------------------------

    private void runSearch() {
        if (loading || notReady()) return;
        final String query = editSearch != null ? editSearch.getText().toString().trim() : "";
        if (query.isEmpty()) {
            setStatus("Enter an owner name, address, or " + cfg.label("id") + " to search.");
            return;
        }
        hideKeyboard();
        loading = true;
        setStatus("Searching for “" + query + "”…");
        submit(() -> {
            try {
                final List<ParcelRecord> results = source.search(query);
                mainHandler.post(() -> {
                    loading = false;
                    onSearchResults(query, results);
                });
            } catch (final Exception e) {
                Log.e(TAG, "Search failed", e);
                mainHandler.post(() -> {
                    loading = false;
                    setStatus("Search error: " + e.getMessage());
                });
            }
        });
    }

    private void onSearchResults(String query, List<ParcelRecord> results) {
        loadedParcels.clear();
        parcelsByKey.clear();
        loadedParcels.addAll(results);
        for (ParcelRecord p : results) {
            parcelsByKey.put(p.key(), p);
        }
        if (mapOverlay != null) {
            mapOverlay.renderParcels(results);
        }
        listHeader = "Search Results";
        if (results.isEmpty()) {
            setStatus("No parcels match “" + query + "”.");
        } else {
            String more = results.size() >= ParcelSource.SEARCH_LIMIT
                    ? " (showing first " + results.size() + " — refine to narrow)" : "";
            setStatus(String.format(Locale.US, "%d match%s for “%s”%s. Tap a card, then Pan To.",
                    results.size(), results.size() == 1 ? "" : "es", query, more));
        }
        refreshList();
    }

    private void showKeyboardOn(final EditText field) {
        if (field == null) return;
        field.requestFocus();
        // Post so focus/layout settle before we ask the IME to show — otherwise ATAK's
        // pane can swallow the request and the keyboard never appears.
        mainHandler.post(() -> {
            try {
                InputMethodManager imm = (InputMethodManager)
                        pluginContext.getSystemService(Context.INPUT_METHOD_SERVICE);
                if (imm != null) {
                    imm.showSoftInput(field, InputMethodManager.SHOW_IMPLICIT);
                }
            } catch (Exception e) {
                Log.d(TAG, "showKeyboard failed: " + e.getMessage());
            }
        });
    }

    private void hideKeyboard() {
        try {
            if (editSearch != null) {
                InputMethodManager imm = (InputMethodManager)
                        pluginContext.getSystemService(Context.INPUT_METHOD_SERVICE);
                if (imm != null) imm.hideSoftInputFromWindow(editSearch.getWindowToken(), 0);
            }
        } catch (Exception ignored) { }
    }

    // ---- Load parcels for the current map extent --------------------------------------------

    private void loadParcelsInView() {
        if (loading || notReady()) return;
        final MapView mapView = MapView.getMapView();
        if (mapView == null) return;

        GeoBounds b = mapView.getBounds();
        if (b == null) {
            setStatus("Could not read map bounds.");
            return;
        }
        final double north = b.getNorth();
        final double south = b.getSouth();
        final double east = b.getEast();
        final double west = b.getWest();

        loading = true;
        setStatus("Loading parcels…");
        submit(() -> {
            try {
                final ParcelSource.Result result =
                        source.fetchInExtent(north, south, east, west);
                mainHandler.post(() -> {
                    loading = false;
                    onParcelsLoaded(result);
                });
            } catch (final Exception e) {
                Log.e(TAG, "Load failed", e);
                mainHandler.post(() -> {
                    loading = false;
                    setStatus("Error loading parcels: " + e.getMessage());
                });
            }
        });
    }

    private void onParcelsLoaded(ParcelSource.Result result) {
        loadedParcels.clear();
        parcelsByKey.clear();
        loadedParcels.addAll(result.parcels);
        for (ParcelRecord p : result.parcels) {
            parcelsByKey.put(p.key(), p);
        }

        if (mapOverlay != null) {
            mapOverlay.renderParcels(result.parcels);
        }
        listHeader = "Parcels in View";

        String roll = " · " + source.describe();
        if (result.parcels.isEmpty()) {
            setStatus("No parcels in this view. Pan to " + cfg.shortName + " and try again.");
        } else if (result.truncated) {
            setStatus(String.format(Locale.US,
                    "⚠ Showing %,d of %,d parcels — zoom in for full coverage.%s",
                    result.parcels.size(), result.totalInView, roll));
        } else {
            setStatus(String.format(Locale.US, "Showing %,d parcels in view.%s",
                    result.parcels.size(), roll));
        }
        refreshList();
    }

    private void clearAll() {
        loadedParcels.clear();
        parcelsByKey.clear();
        if (mapOverlay != null) mapOverlay.clearOverlays();
        if (editSearch != null) editSearch.setText("");
        listHeader = "Parcels";
        setStatus(idleStatus());
        refreshList();
    }

    private void setStatus(String s) {
        if (txtStatus != null) txtStatus.setText(s);
    }

    // ---- Parcel list rows -------------------------------------------------------------------

    private void refreshList() {
        if (layoutParcelList == null) return;
        layoutParcelList.removeAllViews();

        if (txtSectionHeader != null) {
            txtSectionHeader.setText(String.format(Locale.US,
                    "%s (%d)", listHeader, loadedParcels.size()));
        }

        int shown = 0;
        for (final ParcelRecord p : loadedParcels) {
            if (shown++ >= 300) break; // keep the scroll list responsive
            layoutParcelList.addView(buildRow(p));
        }
    }

    private View buildRow(final ParcelRecord p) {
        LinearLayout row = new LinearLayout(pluginContext);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(10, 10, 10, 10);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, 6);
        row.setLayoutParams(lp);
        row.setBackgroundColor(0x1AFFFFFF);
        row.setClickable(true);
        row.setOnClickListener(v -> showDetailPane(p));

        TextView owner = new TextView(pluginContext);
        owner.setText(p.owner != null ? p.owner : "(owner not listed)");
        owner.setTextColor(0xFFFFFFFF);
        owner.setTextSize(15);
        owner.setTypeface(owner.getTypeface(), android.graphics.Typeface.BOLD);
        row.addView(owner);

        TextView sub = new TextView(pluginContext);
        StringBuilder s = new StringBuilder();
        if (p.id != null) s.append(p.id);
        if (p.acres > 0) {
            if (s.length() > 0) s.append("  ·  ");
            s.append(String.format(Locale.US, "%.2f ac", p.acres));
        }
        // Primary address shown in the list = physical property location.
        String primaryAddr = p.siteAddress != null ? p.siteAddress : p.mailAddress;
        if (primaryAddr != null) {
            if (s.length() > 0) s.append("  ·  ");
            s.append(primaryAddr);
        }
        sub.setText(s.toString());
        sub.setTextColor(0xFFAAAAAA);
        sub.setTextSize(12);
        row.addView(sub);

        return row;
    }

    // ---- Detail pane ------------------------------------------------------------------------

    private void showDetailPane(final ParcelRecord p) {
        // Highlight the selected parcel's boundary on the map.
        if (mapOverlay != null) {
            mapOverlay.setSelected(p.key());
        }

        View v = PluginLayoutInflater.inflate(pluginContext, R.layout.parcel_detail_layout, null);
        populateDetail(v, p);

        v.setFocusableInTouchMode(true);
        v.requestFocus();
        v.setOnKeyListener((view, keyCode, event) -> {
            if (keyCode == KeyEvent.KEYCODE_BACK && event.getAction() == KeyEvent.ACTION_UP) {
                showPane();
                return true;
            }
            return false;
        });

        Button btnBack = v.findViewById(R.id.btn_back);
        btnBack.setOnClickListener(x -> showPane());

        Button btnShare = v.findViewById(R.id.btn_share);
        if (btnShare != null) btnShare.setOnClickListener(x -> shareParcel(p));

        Button btnRecord = v.findViewById(R.id.btn_record);
        if (btnRecord != null && p.recordUrl != null) {
            btnRecord.setVisibility(View.VISIBLE);
            btnRecord.setOnClickListener(x -> openRecord(p.recordUrl));
        }

        Button btnPanTo = v.findViewById(R.id.btn_pan_to);
        final double[] c = p.getCentroid();
        if (c != null) {
            btnPanTo.setOnClickListener(x -> panToParcel(p));
        } else {
            btnPanTo.setVisibility(View.GONE);
        }

        detailPane = new PaneBuilder(v)
                .setMetaValue(Pane.RELATIVE_LOCATION, Pane.Location.Default)
                .setMetaValue(Pane.PREFERRED_WIDTH_RATIO, 0.4D)
                .setMetaValue(Pane.PREFERRED_HEIGHT_RATIO, 0.5D)
                .build();

        if (pluginPane != null && uiService.isPaneVisible(pluginPane)) {
            uiService.closePane(pluginPane);
        }
        uiService.showPane(detailPane, null);

        if (c != null) panToParcel(p);

        // Fetch each configured enrichment layer (e.g. E-911) in the background and append it
        // to this card when it returns. Guard against the pane having been replaced by another tap.
        final View detailView = v;
        final Pane thisPane = detailPane;
        for (final RegionConfig.Enrichment e : cfg.enrichments) {
            submit(() -> {
                final List<String[]> rows = EnrichmentService.lookup(p, e);
                if (rows == null) return;
                mainHandler.post(() -> {
                    if (detailPane == thisPane) addSection(detailView, e.title, rows);
                });
            });
        }
    }

    /** Appends a titled section of {label, value, style} rows to the card's enrichment area. */
    private void addSection(View v, String title, List<String[]> rows) {
        LinearLayout box = v.findViewById(R.id.detail_enrich);
        if (box == null) return;
        View rule = new View(pluginContext);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 1);
        lp.setMargins(0, 20, 0, 20);
        rule.setLayoutParams(lp);
        rule.setBackgroundColor(0x33FFFFFF);
        box.addView(rule);
        TextView head = new TextView(pluginContext);
        head.setText(title);
        head.setTextColor(0xFFDFB228);
        head.setTextSize(13);
        head.setTypeface(head.getTypeface(), android.graphics.Typeface.BOLD);
        box.addView(head);
        for (String[] r : rows) addRow(box, r[0], r[1], r[2]);
    }

    /** One "Label: value" line; style "warn" = amber, "dim" = small grey. */
    private void addRow(LinearLayout box, String label, String value, String style) {
        if (value == null || value.isEmpty()) return;
        TextView t = new TextView(pluginContext);
        t.setText(label == null || label.isEmpty() ? value : label + ": " + value);
        t.setTextColor(0xFFFFFFFF);
        t.setTextSize(14);
        t.setPadding(0, 6, 0, 0);
        if ("warn".equals(style)) {
            t.setTextColor(0xFFFFD54F);
        } else if ("dim".equals(style)) {
            t.setTextColor(0xFF999999);
            t.setTextSize(12);
        }
        box.addView(t);
    }

    /** Opens the property-record link in the device browser (ATAK's context, not the plugin's). */
    private void openRecord(String url) {
        try {
            MapView mv = MapView.getMapView();
            Context ctx = mv != null ? mv.getContext() : pluginContext;
            android.content.Intent i = new android.content.Intent(
                    android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url));
            i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
        } catch (Exception e) {
            Log.d(TAG, "cannot open record link: " + e.getMessage());
        }
    }

    /** Sets a TextView's text, or hides any view (GONE) when the value is null/empty. */
    private void setRow(View parent, int id, String s) {
        View t = parent.findViewById(id);
        if (t == null) return;
        if (s == null || s.isEmpty()) {
            t.setVisibility(View.GONE);
        } else {
            t.setVisibility(View.VISIBLE);
            if (t instanceof TextView) ((TextView) t).setText(s);
        }
    }

    private void populateDetail(View v, ParcelRecord p) {
        text(v, R.id.detail_owner, cfg.label("owner") + ": "
                + (p.owner != null ? p.owner : "(not listed)"));
        text(v, R.id.detail_location_label, cfg.label("siteAddress").toUpperCase(Locale.US));
        text(v, R.id.detail_address_label, cfg.label("mailAddress").toUpperCase(Locale.US));
        text(v, R.id.detail_location, p.siteAddress != null ? p.siteAddress : "--");
        text(v, R.id.detail_address, p.mailAddress != null ? p.mailAddress : "--");
        text(v, R.id.detail_citystate, p.mailCityStateZip != null ? p.mailCityStateZip : "");
        if (!cfg.has("siteAddress")) {
            setRow(v, R.id.detail_location_label, null);
            setRow(v, R.id.detail_location, null);
        }
        if (!cfg.has("mailAddress")) {
            setRow(v, R.id.detail_address_label, null);
            setRow(v, R.id.detail_address, null);
            setRow(v, R.id.detail_citystate, null);
        }

        LinearLayout rows = v.findViewById(R.id.detail_rows);
        if (rows != null) {
            addRow(rows, cfg.label("id"), p.id, null);
            addRow(rows, cfg.label("municipality"),
                    p.municipality != null ? p.municipality + cfg.municipalitySuffix : null, null);
            addRow(rows, cfg.label("acres"),
                    p.acres > 0 ? String.format(Locale.US, "%.2f", p.acres) : null, null);
            addRow(rows, cfg.label("landUse"), p.landUseLabel, null);
            addRow(rows, cfg.label("school"), p.school, null);
            for (String[] x : p.extras) addRow(rows, x[0], x[1], x[2]);
        }

        LinearLayout assess = v.findViewById(R.id.detail_assess);
        if (assess != null) {
            addRow(assess, cfg.label("assessedValue"),
                    p.assessedValue > 0 ? ParcelFactory.money(p.assessedValue) : null, null);
            addRow(assess, cfg.label("marketValue"),
                    p.marketValue > 0 ? ParcelFactory.money(p.marketValue) : null, null);
            if (assess.getChildCount() == 0) setRow(v, R.id.detail_assess_section, null);
        }
        double[] c = p.getCentroid();
        text(v, R.id.detail_coords, c != null
                ? String.format(Locale.US, "⌖ %.5f, %.5f", c[0], c[1]) : "");
    }

    private void text(View parent, int id, String s) {
        TextView t = parent.findViewById(id);
        if (t != null) t.setText(s);
    }

    /**
     * Re-centers the map on the parcel at the CURRENT zoom level (a plain pan — no zoom
     * change), so the parcel comes into view without closing in tightly on the owner-name dot.
     * Centers on the bounding-box center so the whole parcel sits centered, not the centroid.
     */
    private void panToParcel(ParcelRecord p) {
        MapView mapView = MapView.getMapView();
        if (mapView == null) return;

        double[] b = p.getBounds();          // [minLat, minLng, maxLat, maxLng]
        GeoPoint center;
        if (b != null) {
            center = new GeoPoint((b[0] + b[2]) / 2.0, (b[1] + b[3]) / 2.0);
        } else {
            double[] c = p.getCentroid();
            if (c == null) return;
            center = new GeoPoint(c[0], c[1]);
        }
        mapView.getMapController().panTo(center, true);
    }

    // ---- Share ------------------------------------------------------------------------------

    /** Meta keys stamped on shared markers so a receiving plugin can reopen the live card. */
    public static final String SHARE_ID_KEY = "takparcels_id";
    public static final String SHARE_ZONE_KEY = "takparcels_zone";
    public static final String SHARE_REGION_KEY = "takparcels_region";
    private static final String SHARE_GROUP = "Shared Parcels";

    /**
     * Shares a single parcel via ATAK's native send dialog (direct to a contact/server, or as
     * a data package). Builds a STANDARD marker + boundary polygon so ANY ATAK client can read
     * the details (they live in the remarks) — no plugin required. The marker is also stamped
     * with the parcel's id/zone/region so recipients who DO have this plugin can reopen the
     * full live card.
     */
    private void shareParcel(ParcelRecord p) {
        MapView mapView = MapView.getMapView();
        if (mapView == null) return;
        double[] c = p.getCentroid();
        if (c == null) {
            setStatus("Can't share — parcel has no location.");
            return;
        }

        try {
            MapGroup root = mapView.getRootGroup();
            MapGroup group = root.findMapGroup(SHARE_GROUP);
            if (group == null) group = root.addGroup(SHARE_GROUP);

            String base = p.key();
            String remarks = ParcelMapOverlay.buildRemarks(cfg, p);

            // Boundary polygon — a standard DrawingShape any client renders.
            java.util.List<double[]> ring = p.getRing();
            com.atakmap.android.drawing.mapItems.DrawingShape shape = null;
            if (ring != null && ring.size() >= 3) {
                java.util.List<double[]> closed = new java.util.ArrayList<>(ring);
                double[] f = closed.get(0), l = closed.get(closed.size() - 1);
                if (f[0] != l[0] || f[1] != l[1]) closed.add(new double[]{f[0], f[1]});
                GeoPoint[] pts = new GeoPoint[closed.size()];
                for (int i = 0; i < closed.size(); i++) {
                    pts[i] = new GeoPoint(closed.get(i)[0], closed.get(i)[1]);
                }
                shape = new com.atakmap.android.drawing.mapItems.DrawingShape(
                        mapView, group, "shared-parcel-shape-" + base + "-" + System.identityHashCode(p));
                shape.setPoints(pts);
                shape.setStrokeColor(0xFFFFEB3B);
                shape.setStrokeWeight(2.0d);
                shape.setTitle("Parcel " + (p.id != null ? p.id : ""));
                shape.setMetaBoolean("archive", true);
                group.addItem(shape);
            }

            // Center marker — standard neutral-ground point, all info in remarks.
            String uid = "shared-parcel-" + base + "-" + System.identityHashCode(p);
            locallySharedUids.add(uid);   // so we don't prompt ourselves on the echo
            com.atakmap.android.maps.Marker marker =
                    new com.atakmap.android.maps.Marker(new GeoPoint(c[0], c[1]), uid);
            marker.setType("a-n-G");
            marker.setMetaString("callsign", shareCallsign(p));
            marker.setMetaString("how", "h-g-i-g-o");
            marker.setMetaString("remarks", remarks);
            marker.setMetaBoolean("archive", true);
            marker.setMetaBoolean("readiness", true);
            // Plugin hook: recipients with this plugin can reopen the live card from these.
            if (p.id != null) {
                marker.setMetaString(SHARE_ID_KEY, p.id);
                marker.setMetaString(SHARE_REGION_KEY, cfg.id);
                if (p.zone != null) marker.setMetaString(SHARE_ZONE_KEY, p.zone);
            }
            group.addItem(marker);

            // Native send dialog: contact/server + data package, chosen by the user.
            com.atakmap.android.importexport.send.SendDialog.Builder b =
                    new com.atakmap.android.importexport.send.SendDialog.Builder(mapView)
                            .setName(shareCallsign(p))
                            .addMapItem(marker);
            if (shape != null) b.addMapItem(shape);
            b.show();
        } catch (Throwable t) {
            Log.e(TAG, "shareParcel failed", t);
            setStatus("Share failed: " + t.getMessage());
        }
    }

    // Remembers shares we've already prompted for, so an incoming parcel doesn't pop the
    // dialog repeatedly (CoT items can be re-imported on updates).
    private final java.util.Set<String> promptedShares = new java.util.HashSet<>();
    // UIDs of markers WE shared this session — skip prompting on our own outgoing/echoed items.
    private final java.util.Set<String> locallySharedUids = new java.util.HashSet<>();

    /**
     * Pops a "shared parcel received" dialog (Cancel / Go To). Go To opens the live card and
     * snaps the map to the parcel. Fires when another user shares a parcel to us — NOT for our
     * own outgoing shares (which ATAK echoes back through the same receive path).
     */
    private void promptSharedParcel(final String uid, final String id, final String zone) {
        if (id == null) return;
        if (uid != null && locallySharedUids.contains(uid)) return;  // our own share — ignore
        String key = (zone != null ? zone + " " : "") + id;
        if (!promptedShares.add(key)) return;   // already prompted this one

        MapView mapView = MapView.getMapView();
        Context ctx = mapView != null ? mapView.getContext() : pluginContext;
        try {
            new android.app.AlertDialog.Builder(ctx)
                    .setTitle("Shared Parcel Received")
                    .setMessage("A " + cfg.shortName + " parcel was shared with you:\n\n"
                            + cfg.label("id") + " " + id
                            + "\n\nOpen it in " + pluginContext.getString(R.string.app_name) + "?")
                    .setNegativeButton("Cancel", (d, w) -> d.dismiss())
                    .setPositiveButton("Go To", (d, w) -> openSharedParcel(id, zone))
                    .show();
        } catch (Throwable t) {
            Log.d(TAG, "share prompt failed: " + t.getMessage());
        }
    }

    /**
     * Reopens a shared parcel's full live card: re-queries the source by id and shows the
     * detail pane (which also pans the map to it). Runs from the received-share prompt's
     * "Go To" and when a plugin user taps a shared marker carrying this region's id tag.
     */
    private void openSharedParcel(final String id, final String zone) {
        if (notReady()) return;
        setStatusSafe("Opening shared parcel " + id + "…");
        submit(() -> {
            try {
                final ParcelRecord rec = source.fetchById(id, zone);
                mainHandler.post(() -> {
                    if (rec != null) {
                        showPane();          // ensure the plugin UI is up
                        showDetailPane(rec);
                    } else {
                        setStatusSafe("Shared parcel " + id + " not found in the current data.");
                    }
                });
            } catch (Exception e) {
                Log.e(TAG, "openSharedParcel failed", e);
                mainHandler.post(() -> setStatusSafe("Couldn't open shared parcel: " + e.getMessage()));
            }
        });
    }

    /** setStatus that no-ops if the main pane UI isn't built yet. */
    private void setStatusSafe(String s) {
        if (txtStatus != null) txtStatus.setText(s);
    }

    private String shareCallsign(ParcelRecord p) {
        return ParcelMapOverlay.parcelCallsign(p);
    }
}
