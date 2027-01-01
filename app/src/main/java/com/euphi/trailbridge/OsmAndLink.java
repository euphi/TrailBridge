package com.euphi.trailbridge;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.KeyEvent;

import androidx.core.content.FileProvider;

import net.osmand.aidlapi.IOsmAndAidlCallback;
import net.osmand.aidlapi.IOsmAndAidlInterface;
import net.osmand.aidlapi.gpx.AGpxBitmap;
import net.osmand.aidlapi.gpx.ImportGpxParams;
import net.osmand.aidlapi.info.AppInfoParams;
import net.osmand.aidlapi.logcat.OnLogcatMessageParams;
import net.osmand.aidlapi.navigation.NavigateGpxParams;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import net.osmand.aidlapi.navigation.ADirectionInfo;
import net.osmand.aidlapi.navigation.ANavigationUpdateParams;
import net.osmand.aidlapi.navigation.OnVoiceNavigationParams;
import net.osmand.aidlapi.search.SearchResult;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Binds to OsmAnd's AIDL service (OsmandAidlServiceV2), subscribes for turn
 * push notifications, and polls getAppInfo() for the richer trip data
 * (street names, the maneuver after next, remaining distance/time).
 *
 * Every method/field/action name in here is verified against OsmAnd's own
 * source (osmandapp/OsmAnd, master branch, Sept. 2026):
 *  - Service action + gating:  OsmAnd/src/net/osmand/aidl/OsmandAidlServiceV2.java
 *  - Interface + callback:     OsmAnd-api/src/net/osmand/aidlapi/IOsmAndAidlInterface.aidl,
 *                              IOsmAndAidlCallback.aidl
 *  - turnInfo bundle keys:     OsmAnd/src/net/osmand/plus/helpers/ExternalApiHelper.java
 *                              (PARAM_NT_DIRECTION_*, PARAM_NT_DISTANCE, prefixes
 *                              "current_" / "next_" / "after_next" -- note: no
 *                              underscore after "after_next", that's not a typo)
 *  - turn type strings:        OsmAnd-java/src/main/java/net/osmand/router/TurnType.java
 *
 * Not yet in this class (Meilenstein 1 is "prove the data is right"): no BLE
 * here at all. onNavState() is called on the main thread with whatever we
 * most recently assembled; MainActivity just displays it for now.
 */
public class OsmAndLink {

    private static final String TAG = "OsmAndLink";

    /** Free, paid, nightly build -- tried in this order. */
    private static final String[] CANDIDATE_PACKAGES = {"net.osmand.plus", "net.osmand", "net.osmand.dev"};

    private static final String SERVICE_ACTION = "net.osmand.aidl.OsmandAidlServiceV2";

    /** How often we poll getAppInfo() for street names / ETA / after-next turn. */
    private static final long POLL_INTERVAL_MS = 1000L;

    /**
     * Right as you pass a turn, OsmAnd briefly reports no next-maneuver info
     * while it recalculates (turnInfo null, or next_turn_type/distance not
     * updated yet) -- observed to clear again well under 2s later. Only
     * relay a switch to "not navigating" once it has persisted this long, so
     * that blip doesn't flash a "no navigation" icon on the BikeComputer.
     */
    private static final long NONE_DEBOUNCE_MS = 2500L;

    /** What the status text means -- the UI colours its dot by this, not by parsing the text. */
    public enum Status { IDLE, CONNECTED, ATTENTION, ERROR }

    public interface Listener {
        void onStatusChanged(String status, Status kind);

        void onNavState(NavState state);
    }

    private final Context appContext;
    private final Listener listener;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    // volatile: importGpx() is called from a worker thread
    private volatile IOsmAndAidlInterface iface;
    private volatile String osmandPackage;
    private boolean bound = false;
    private boolean subscribed = false;
    private NavState lastState = NavState.NONE;
    private long noNavSinceMs = -1L;

    private final Runnable pollTask = new Runnable() {
        @Override
        public void run() {
            poll();
            mainHandler.postDelayed(this, POLL_INTERVAL_MS);
        }
    };

    public OsmAndLink(Context context, Listener listener) {
        this.appContext = context.getApplicationContext();
        this.listener = listener;
    }

    public void start() {
        // Bound already: a connection that was lost comes back by itself
        // (BIND_AUTO_CREATE restarts OsmAnd's service), a second bindService()
        // would only pile up a binding that stop() never releases.
        if (bound) return;
        String pkg = findInstalledOsmAnd();
        if (pkg == null) {
            setStatus(Status.ERROR, appContext.getString(R.string.osmand_not_found));
            return;
        }
        osmandPackage = pkg;
        Intent intent = new Intent(SERVICE_ACTION);
        intent.setPackage(pkg);
        // The binding exists from the moment bindService() says yes, whether or
        // not OsmAnd ever answers -- it is what stop() has to undo, so it is
        // tracked here and not only once onServiceConnected arrives.
        bound = appContext.bindService(intent, connection, Context.BIND_AUTO_CREATE);
        if (!bound) {
            setStatus(Status.ERROR, appContext.getString(R.string.osmand_bind_refused, pkg));
        } else {
            setStatus(Status.ATTENTION, appContext.getString(R.string.osmand_connecting, pkg));
        }
    }

    public void stop() {
        mainHandler.removeCallbacks(pollTask);
        if (bound) {
            appContext.unbindService(connection);
            bound = false;
        }
        iface = null;
        subscribed = false;
    }

    /**
     * Package visibility is restricted from Android 11 on -- without the
     * matching <queries> entries in AndroidManifest.xml this returns null
     * even when OsmAnd is plainly installed.
     */
    private String findInstalledOsmAnd() {
        PackageManager pm = appContext.getPackageManager();
        for (String pkg : CANDIDATE_PACKAGES) {
            try {
                pm.getPackageInfo(pkg, 0);
                return pkg;
            } catch (PackageManager.NameNotFoundException e) {
                // try next candidate
            }
        }
        return null;
    }

    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            iface = IOsmAndAidlInterface.Stub.asInterface(service);
            subscribe();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            // OsmAnd's process is gone; the binding stays (`bound`), and the
            // system reconnects us once OsmAnd is back.
            subscribed = false;
            iface = null;
            mainHandler.removeCallbacks(pollTask);
            setStatus(Status.ERROR, appContext.getString(R.string.osmand_lost));
        }

        @Override
        public void onBindingDied(ComponentName name) {
            // OsmAnd was updated or removed: this binding will never come back
            // on its own. Release it and bind anew.
            stop();
            start();
        }
    };

    private void subscribe() {
        IOsmAndAidlInterface i = iface;
        if (i == null) return;
        try {
            ANavigationUpdateParams params = new ANavigationUpdateParams();
            params.setSubscribeToUpdates(true);
            params.setCallbackId(0L);
            long id = i.registerForNavigationUpdates(params, callback);
            subscribed = id >= 0;
            if (subscribed) {
                setStatus(Status.CONNECTED, appContext.getString(R.string.osmand_connected_waiting));
                mainHandler.removeCallbacks(pollTask);
                mainHandler.post(pollTask);
            } else {
                // This is the expected result on first contact -- see class
                // javadoc: OsmAnd registers unknown callers as disabled.
                setStatus(Status.ATTENTION, appContext.getString(R.string.osmand_not_enabled));
            }
        } catch (Exception e) {
            subscribed = false;
            Log.w(TAG, "registerForNavigationUpdates failed", e);
            setStatus(Status.ERROR, appContext.getString(R.string.osmand_register_error, e.getMessage()));
        }
    }

    /**
     * Puts a GPX file into OsmAnd's track list and shows it on the map (AIDL importGpx). The file goes over
     * as a FileProvider URI -- as a raw string it would have to pass the Binder buffer (1 MB, two bytes per
     * character), which a long track with elevation does not fit. Blocks until OsmAnd has answered: call it
     * off the main thread.
     *
     * @param destinationName file name in OsmAnd's track list
     * @return false if OsmAnd is not connected or did not take the file
     */
    public boolean importGpx(File gpx, String destinationName) {
        IOsmAndAidlInterface i = iface;
        if (i == null) return false;
        try {
            return i.importGpx(new ImportGpxParams(uriForOsmAnd(gpx), destinationName, "orange", true));
        } catch (Exception e) {
            Log.w(TAG, "importGpx failed", e);
            return false;
        }
    }

    /** Opens OsmAnd or brings it back to the front; null if it is not installed. */
    public Intent launchIntent() {
        String pkg = findInstalledOsmAnd();
        return pkg == null ? null : appContext.getPackageManager().getLaunchIntentForPackage(pkg);
    }

    /** Whether OsmAnd's map is on the screen right now (false as well when not connected). Any thread. */
    public boolean isMapVisible() {
        IOsmAndAidlInterface i = iface;
        if (i == null) return false;
        try {
            AppInfoParams info = i.getAppInfo();
            return info != null && info.isMapVisible();
        } catch (Exception e) {
            Log.w(TAG, "getAppInfo failed", e);
            return false;
        }
    }

    /**
     * Starts a navigation along a GPX file in OsmAnd (AIDL navigateGpx), without OsmAnd asking first and
     * replacing a navigation that is running. Same transfer and threading as {@link #importGpx}.
     * Only while OsmAnd's map is visible, see {@link OsmAndStarter}.
     *
     * @return false if OsmAnd is not connected or did not start
     */
    public boolean navigateGpx(File gpx, String name) {
        IOsmAndAidlInterface i = iface;
        if (i == null) return false;
        try {
            NavigateGpxParams params = new NavigateGpxParams(uriForOsmAnd(gpx), true, true);
            params.setFileName(name);
            // Must be set (boxed in the API, written to the Parcel unchecked: null throws a NullPointerException).
            // true: the whole track from its start. Otherwise OsmAnd joins it at the nearest point -- on a
            // round trip that is the destination, which is where the rider stands: arrived at once.
            params.setPassWholeRoute(true);
            return i.navigateGpx(params);
        } catch (Exception e) {
            Log.w(TAG, "navigateGpx failed", e);
            return false;
        }
    }

    /** A content URI for the file that only OsmAnd may read (FileProvider, see res/xml/file_paths.xml). */
    private Uri uriForOsmAnd(File file) {
        String pkg = osmandPackage;
        if (pkg == null) throw new IllegalStateException("OsmAnd not found");
        Uri uri = FileProvider.getUriForFile(appContext, appContext.getPackageName() + ".files", file);
        appContext.grantUriPermission(pkg, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        return uri;
    }

    /** Re-attempt the subscription without re-binding -- for a "Retry" button
     *  after the user has gone into OsmAnd's plugin settings. */
    public void retrySubscribe() {
        if (iface != null && !subscribed) {
            subscribe();
        } else if (iface == null) {
            start();   // does nothing while bound: the reconnect is the system's job
        }
    }

    private void poll() {
        IOsmAndAidlInterface i = iface;
        if (i == null) return;
        AppInfoParams info;
        try {
            info = i.getAppInfo();
        } catch (Exception e) {
            Log.w(TAG, "getAppInfo failed", e);
            return;
        }
        NavState state = parse(info);

        if (!state.navigating) {
            long now = SystemClock.elapsedRealtime();
            if (noNavSinceMs < 0) {
                noNavSinceMs = now;
            }
            if (now - noNavSinceMs < NONE_DEBOUNCE_MS) {
                return; // transient blip -- keep showing the last real state
            }
        } else {
            noNavSinceMs = -1L;
        }

        if (!state.equals(lastState)) {
            lastState = state;
            if (listener != null) {
                listener.onNavState(state);
            }
        }
    }

    /**
     * Build a NavState from AppInfoParams.getTurnInfo(). Bundle keys and their
     * origin are documented on the class itself -- see ExternalApiHelper in
     * the OsmAnd source for the authoritative list.
     */
    private NavState parse(AppInfoParams info) {
        if (info == null) {
            return NavState.NONE;
        }
        Bundle turnInfo = info.getTurnInfo();
        if (turnInfo == null) {
            // getAppInfo() only fills turnInfo once routingHelper.isRouteCalculated();
            // null here means "not currently navigating", not an error.
            return NavState.NONE;
        }

        String nextType = turnInfo.getString("next_turn_type");
        String nextName = turnInfo.getString("next_turn_name");
        int nextDistance = turnInfo.getInt("next_turn_distance", 0);
        String rawNextLanes = turnInfo.getString("next_turn_lanes");
        logLanes("next_turn_lanes", rawNextLanes);
        List<Lane> lanes = parseLanes(rawNextLanes);

        // Note the missing underscore: OsmAnd really does write "after_next"
        // + "turn_type" = "after_nextturn_type", not "after_next_turn_type".
        String afterType = turnInfo.getString("after_nextturn_type");
        String afterName = turnInfo.getString("after_nextturn_name");
        int afterDistance = turnInfo.getInt("after_nextturn_distance", 0);
        String rawAfterLanes = turnInfo.getString("after_nextturn_lanes");
        logLanes("after_nextturn_lanes", rawAfterLanes);
        List<Lane> afterLanes = parseLanes(rawAfterLanes);

        int maneuver = Maneuver.fromOsmAndXml(nextType);
        int exit = Maneuver.roundaboutExit(nextType);
        int nextManeuver = Maneuver.fromOsmAndXml(afterType);

        boolean navigating = maneuver != Maneuver.NONE || nextDistance > 0;

        // OsmAnd doesn't currently give us a lane-choice point independent of
        // the maneuver point -- turn_lanes hangs off the very same
        // RouteDirectionInfo as the turn distance. There IS a second
        // mechanism in ExternalApiHelper#getRouteDirectionsInfo meant for an
        // earlier, unannounced lane point ("no_speak_next_" bundle prefix),
        // but its return value is discarded there (verified against current
        // OsmAnd master, Sept. 2026) -- so it's unusable today. Once that's
        // fixed upstream (or another source is found), only this line needs
        // to change; PROTOCOL.md already carries LANE_DISTANCE_M/
        // NEXT_LANE_DISTANCE_M as tags independent from MANEUVER_DISTANCE_M.
        return new NavState(navigating, maneuver, nextDistance, exit, nextName, lanes, nextDistance,
                nextManeuver, afterDistance, afterName, afterLanes, afterDistance,
                info.getLeftDistance(), info.getLeftTime());
    }

    /**
     * Parses the "next_turn_lanes"/"after_nextturn_lanes" bundle value --
     * ExternalApiHelper#updateRouteDirectionInfo writes
     * bundle.putString(prefix + "turn_lanes", Arrays.toString(tt.getLanes())),
     * i.e. a literal Arrays.toString(int[]) such as "[5, 3, 9]" or "[]".
     * Absent/null (no lane data at all) is the common case on plain
     * cycleways -- turn:lanes is primarily a road-tagging concept.
     */
    private static List<Lane> parseLanes(String arraysToString) {
        if (arraysToString == null) {
            return Collections.emptyList();
        }
        String inner = arraysToString.trim();
        if (inner.startsWith("[") && inner.endsWith("]")) {
            inner = inner.substring(1, inner.length() - 1);
        }
        inner = inner.trim();
        if (inner.isEmpty()) {
            return Collections.emptyList();
        }
        String[] parts = inner.split(",");
        List<Lane> lanes = new ArrayList<>(parts.length);
        for (String part : parts) {
            try {
                lanes.add(Lane.fromOsmAndLaneValue(Integer.parseInt(part.trim())));
            } catch (NumberFormatException e) {
                Log.w(TAG, "unparsable lane value in \"" + arraysToString + "\"");
            }
        }
        return lanes;
    }

    /** The raw lane strings as last logged, so that a poll that brings nothing new logs nothing. */
    private final java.util.Map<String, String> loggedLanes = new java.util.HashMap<>();
    /** Longer than this and the debug log starts over (a ride's worth of changes is a few kB). */
    private static final long MAX_DEBUG_LOG_BYTES = 256 * 1024;

    /**
     * Raw material for LANE-COUNT-BUG.md: the lane strings exactly as OsmAnd
     * hands them over -- but only when they change, not once a second.
     *
     * Logcat is unreliable on some devices (verified: nothing from this
     * app's process ever reaches `adb logcat` on the Telekom Lynx test
     * phone, despite the foreground service and USB debugging both being
     * active) -- so debug builds also mirror the strings into a plain file.
     * Read with `adb shell run-as com.euphi.trailbridge cat
     * files/lane_debug.log` (run-as needs a debuggable app). Release builds
     * write no file: it would grow for as long as the app is installed.
     */
    private void logLanes(String key, String raw) {
        String value = String.valueOf(raw);
        if (value.equals(loggedLanes.put(key, value))) return;
        Log.i(TAG, "raw " + key + "=" + value);
        if (!BuildConfig.DEBUG) return;
        File f = new File(appContext.getFilesDir(), "lane_debug.log");
        if (f.length() > MAX_DEBUG_LOG_BYTES && !f.delete()) return;
        try (FileWriter w = new FileWriter(f, true)) {
            w.write(System.currentTimeMillis() + " " + key + "=" + value + "\n");
        } catch (IOException e) {
            Log.w(TAG, "debug log write failed", e);
        }
    }

    private void setStatus(Status kind, String status) {
        Log.i(TAG, status);
        if (listener != null) {
            mainHandler.post(() -> listener.onStatusChanged(status, kind));
        }
    }

    /**
     * All methods must be implemented -- AIDL has no partial stubs -- but only
     * updateNavigationInfo() triggers anything here. It mainly exists so a
     * turn change is reflected within milliseconds rather than waiting up to
     * POLL_INTERVAL_MS for the next poll() tick; poll() still does the actual
     * work since it alone has the street names / after-next / ETA fields.
     */
    private final IOsmAndAidlCallback.Stub callback = new IOsmAndAidlCallback.Stub() {
        @Override
        public void updateNavigationInfo(ADirectionInfo directionInfo) {
            mainHandler.post(OsmAndLink.this::poll);
        }

        @Override
        public void onSearchComplete(List<SearchResult> resultSet) {
        }

        @Override
        public void onUpdate() {
        }

        @Override
        public void onAppInitialized() {
        }

        @Override
        public void onGpxBitmapCreated(AGpxBitmap bitmap) {
        }

        @Override
        public void onContextMenuButtonClicked(int buttonId, String pointId, String layerId) {
        }

        @Override
        public void onVoiceRouterNotify(OnVoiceNavigationParams params) {
        }

        @Override
        public void onKeyEvent(KeyEvent params) {
        }

        @Override
        public void onLogcatMessage(OnLogcatMessageParams params) {
        }
    };
}
