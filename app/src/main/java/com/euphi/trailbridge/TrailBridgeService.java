package com.euphi.trailbridge;

import android.Manifest;
import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.widget.Toast;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.text.DateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Haelt OsmAndLink und BikeComputerGattServer am Leben, unabhaengig vom
 * Lebenszyklus von MainActivity. Ohne diesen Service wuerde
 * Activity.onStop() (z.B. beim Sperren des Bildschirms -- genau der
 * Anwendungsfall dieser App auf dem Fahrrad) Advertising und GATT-Server
 * sofort abwuergen.
 *
 * Zusaetzlich spielt der Service eine importierte GPX-Route ab
 * (RouteNavigator, gespeist von GpsLink) -- solange sie aktiv ist, ersetzt
 * sie die OsmAnd-Daten im Nav-Service, sendet das Hoehenprofil und stellt die
 * Streckenuebersicht (Wegpunkte, Anstiege) zum Lesen bereit.
 *
 * Fuer Testzwecke kann die Route auch "abgefahren" werden (RoutePlayer): der
 * Service erzeugt dann einmal pro Sekunde eine Fake-Position samt simulierten
 * Sensorwerten (Geschwindigkeit, Puls, Trittfrequenz) und schickt sie statt
 * des echten GPS-Fixes an den BikeComputer und in den RouteNavigator.
 *
 * Ausserdem holt der Service die geplante Route vom BikeLog-Dienst ab
 * (PlannedRouteClient), beim Start und danach alle 15 Minuten -- aber nur, solange
 * weder Navigation noch Testfahrt laufen, denn eine neue Route beendet beide.
 *
 * MainActivity bindet sich nur noch dran, um Status-Updates fuers UI zu
 * bekommen; der Service selbst laeuft als Foreground Service mit
 * Dauerbenachrichtigung weiter, auch wenn keine Activity gebunden ist.
 */
public class TrailBridgeService extends Service
        implements OsmAndLink.Listener, GpsLink.Listener, BikeComputerGattServer.Listener {

    public interface UiListener {
        void onStatusChanged(String status, OsmAndLink.Status kind);
        void onNavState(NavState state);
        void onGpsStatusChanged(String status);
        void onPositionUpdate(PositionState state);
        void onSubscriberCountChanged(int count);
        void onBleError(String message);
        /**
         * @param summary "" if no route is loaded
         * @param error   summary is the message of a failed import; the loaded route (if any) stays as it was
         */
        void onRouteChanged(String summary, boolean active, boolean error);
        /** @param state null if no route is loaded */
        void onPlaybackChanged(@Nullable PlaybackState state);
        /**
         * The elevation profile that is currently on its way to the BikeComputer
         * (see PROTOCOL.md "Höhenprofil-Service").
         * @param frame null if there is none (no climb ahead, route ended, ...)
         */
        default void onProfileChanged(@Nullable ProfileFrame frame) {
        }
        /**
         * What the last look for a planned route (BikeLog) found.
         * @param status "" if there was none yet
         * @param error  the check failed or the route could not be loaded
         */
        default void onPlannedRouteStatus(String status, boolean error) {
        }
        /** The navi mode (NaviActivity) is the listener: the rider uses the phone's own screen. */
        default boolean isNaviMode() {
            return false;
        }
    }

    public static final String ACTION_STOP = "com.euphi.trailbridge.action.STOP";
    private static final String ACTION_IDLE_CHECK = "com.euphi.trailbridge.action.IDLE_CHECK";
    private static final String CHANNEL_ID = "trailbridge_running";
    private static final int NOTIFICATION_ID = 1;
    private static final String TAG = "TrailBridge";
    private static final String PREFS = "trailbridge";
    private static final String PREF_ROUTE_ACTIVE = "route_active";
    private static final String PREF_EMULATE_HR = "emulate_hr";
    private static final String PREF_EMULATE_CAD = "emulate_cad";
    private static final String PREF_EMULATE_POWER = "emulate_power";
    private static final long PLAYBACK_TICK_MS = 1000L;
    private static final String ROUTE_FILE = "route.gpx";
    private static final long PLANNED_INTERVAL_MS = 15 * 60 * 1000L;
    private static final String ROUTES_CHANNEL_ID = "trailbridge_routes";
    private static final int ROUTE_NOTIFICATION_ID = 2;

    private final IBinder binder = new LocalBinder();

    private OsmAndLink osmAndLink;
    private GpsLink gpsLink;
    private BikeComputerGattServer gattServer;
    @Nullable private UiListener uiListener;

    // MainActivity ruft TrailBridgeService.start() bei jedem onStart() auf
    // (auch wenn der Service laengst laeuft, z.B. nach Bildschirm an/aus)
    // -- onStartCommand() muss daher idempotent sein, sonst startet
    // osmAndLink.start()/gattServer.start() ein zweites Mal auf demselben
    // Objekt und startAdvertising() schlaegt mit
    // ADVERTISE_FAILED_ALREADY_STARTED fehl.
    private boolean started = false;

    // ---- importierte GPX-Route ----
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    @Nullable private GpxRoute route;
    private String routeSummary = "";
    @Nullable private RouteNavigator navigator;   // nur solange die Route aktiv ist
    // Letzter OsmAnd-Stand, damit er nach "Route beenden" sofort wieder greift.
    @Nullable private NavState lastOsmAndNav;
    @Nullable private OsmAndCourse osmAndCourse;     // of the loaded route
    // Zaehlt mit jeder neuen Streckenuebersicht weiter (1..255, nie 0), auch ueber Routen
    // hinweg: der BikeComputer erkennt daran, dass er neu lesen muss. 0 = keine Uebersicht.
    private int overviewRevision = 0;

    // ---- Testfahrt (GPX abspielen) ----
    @Nullable private RoutePlayer player;          // zur geladenen Route, auch ohne laufende Testfahrt
    private boolean playbackActive = false;        // Fake-Position wird gesendet (spielt oder pausiert)
    private boolean playbackPlaying = false;
    private boolean playbackStartedRoute = false;  // die Testfahrt hat die Navigation gestartet
    private long playbackLastTickMs;
    private boolean emulateHr = true;
    private boolean emulateCad = true;
    private boolean emulatePower = true;
    // Der echte GPS-Fix laeuft waehrend der Testfahrt weiter, wird aber nicht weitergereicht.
    @Nullable private PositionState lastRealPosition;
    @Nullable private PlaybackState lastPlayback;
    @Nullable private ProfileFrame lastProfile;
    private final Runnable playbackTick = this::onPlaybackTick;

    // ---- Selbst beenden bei Leerlauf (siehe IdleWatch) ----
    private IdleWatch idleWatch;
    // Der Leerlauf hat den Dienst beendet, aber eine Activity haelt ihn noch gebunden am
    // Leben: GPS und Benachrichtigung sind weg, bis etwas Sinnvolles passiert (resumeIfIdleStopped).
    private boolean idleStopped = false;

    // ---- Geplante Routen (BikeLog) ----
    // Eigener Thread: ein haengendes Netz soll das Parsen einer GPX nicht aufhalten.
    private final ExecutorService netWorker = Executors.newSingleThreadExecutor();
    private boolean osmAndStarting = false;     // main thread only
    private final Runnable plannedTick = this::onPlannedTick;
    private boolean plannedCheckRunning = false;
    // elapsedRealtime der letzten Abfrage; zu Beginn "lange her", damit gleich die erste kommt.
    private long plannedCheckedAtMs = -PLANNED_INTERVAL_MS;
    private String lastPlannedStatus = "";
    private boolean lastPlannedError = false;

    // Zuletzt bekannter Stand, damit eine (neu) gebundene Activity sofort den
    // aktuellen Stand zeigt statt bis zum naechsten Event zu warten.
    private String lastStatus = "";
    private OsmAndLink.Status lastStatusKind = OsmAndLink.Status.IDLE;
    @Nullable private NavState lastNavState;
    private String lastGpsStatus = "";
    @Nullable private PositionState lastPositionState;
    private int lastSubscriberCount = 0;
    @Nullable private String lastBleError;

    public class LocalBinder extends Binder {
        TrailBridgeService getService() {
            return TrailBridgeService.this;
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        osmAndLink = new OsmAndLink(this, this);
        gpsLink = new GpsLink(this, this);
        gattServer = new BikeComputerGattServer(this, this);
        idleWatch = new IdleWatch(SystemClock.elapsedRealtime());
        createNotificationChannel();
        SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        emulateHr = prefs.getBoolean(PREF_EMULATE_HR, true);
        emulateCad = prefs.getBoolean(PREF_EMULATE_CAD, true);
        emulatePower = prefs.getBoolean(PREF_EMULATE_POWER, true);
        restoreRoute();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (intent != null && ACTION_IDLE_CHECK.equals(intent.getAction())) {
            if (!started || idleStopped) {
                // The alarm outlived the process (nothing is running that could be idle), or
                // the service is already over and only still bound.
                if (!started) stopSelf();
                return START_NOT_STICKY;
            }
            // Not over yet (the rider came back, or the time was changed): the alarm goes on.
            if (!evaluateIdle()) scheduleIdleAlarm();
            return START_STICKY;
        }
        if (idleStopped) {
            // Back from an idle stop (see resumeIfIdleStopped): the idle time starts over,
            // else the alarm set below would fire at once and end the service again.
            idleStopped = false;
            idleWatch.restart(SystemClock.elapsedRealtime());
        }
        startForegroundNotification();
        if (!started) {
            started = true;
            // Wird nur aufgerufen, nachdem MainActivity die Bluetooth-Berechtigungen
            // bekommen hat (MainActivity.startServiceIfPermitted) -- der
            // Service selbst kann keine Berechtigungsdialoge zeigen.
            osmAndLink.start();
            gattServer.start();
            mainHandler.postDelayed(plannedTick, PLANNED_INTERVAL_MS);
        }
        // Standort ist optional und kann später dazukommen: GpsLink.start() tut nichts, wenn
        // es schon läuft, und meldet sonst die fehlende Berechtigung.
        gpsLink.start();
        scheduleIdleAlarm();
        // Beim Start des Dienstes; danach auch bei jedem Öffnen der App, falls der Timer im
        // Schlaf des Handys stehen geblieben ist und die letzte Abfrage lange her ist.
        if (SystemClock.elapsedRealtime() - plannedCheckedAtMs >= PLANNED_INTERVAL_MS) {
            checkPlannedRoute();
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        // Auch die Ergebnisse der Worker: sie duerfen nach dem Ende nichts mehr anstossen.
        mainHandler.removeCallbacksAndMessages(null);
        cancelIdleAlarm();
        worker.shutdownNow();
        netWorker.shutdownNow();
        osmAndLink.stop();
        gpsLink.stop();
        gattServer.stop();
        super.onDestroy();
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    // ---- API fuer die (optional) gebundene MainActivity ----

    public void setUiListener(@Nullable UiListener listener) {
        this.uiListener = listener;
        restartIdle();
        if (listener != null) {
            // aktuellen Stand sofort nachreichen
            listener.onStatusChanged(lastStatus, lastStatusKind);
            if (lastNavState != null) listener.onNavState(lastNavState);
            listener.onGpsStatusChanged(lastGpsStatus);
            if (lastPositionState != null) listener.onPositionUpdate(lastPositionState);
            listener.onSubscriberCountChanged(lastSubscriberCount);
            if (lastBleError != null) listener.onBleError(lastBleError);
            listener.onRouteChanged(routeSummary, navigator != null, false);
            listener.onPlaybackChanged(lastPlayback);
            listener.onProfileChanged(lastProfile);
            listener.onPlannedRouteStatus(lastPlannedStatus, lastPlannedError);
        }
    }

    /**
     * Detaches a listener -- but only if it is still the current one: when one
     * activity hands over to another, the old one's onStop may arrive after the new
     * one has already registered.
     */
    public void removeUiListener(UiListener listener) {
        if (uiListener == listener) {
            uiListener = null;
            restartIdle();
        }
    }

    /** The rider changed how long the service may idle (AutoStopSettings). */
    public void onAutoStopChanged() {
        scheduleIdleAlarm();
    }

    // ---- Selbst beenden ----

    private long idleTimeoutMs() {
        return new AutoStopSettings(this).minutes() * 60_000L;
    }

    private PendingIntent idleAlarmIntent() {
        Intent intent = new Intent(this, TrailBridgeService.class).setAction(ACTION_IDLE_CHECK);
        return PendingIntent.getService(this, 1, intent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    /**
     * Sets the alarm for the end of the idle time, or cancels it (active, or switched off). An alarm, not
     * a Handler delay: that one stands still in the phone's deep sleep, and the idle phone in a pocket is
     * exactly the case. Inexact, but allowed while idle -- a few minutes late do not matter.
     */
    private void scheduleIdleAlarm() {
        long due = idleWatch.dueAtMs(idleTimeoutMs());
        if (due < 0) {
            cancelIdleAlarm();
            return;
        }
        getSystemService(AlarmManager.class).setAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP, due, idleAlarmIntent());
    }

    private void cancelIdleAlarm() {
        getSystemService(AlarmManager.class).cancel(idleAlarmIntent());
    }

    /** Somebody opened or left the app: the idle time, if there is one, starts over. */
    private void restartIdle() {
        idleWatch.restart(SystemClock.elapsedRealtime());
        if (!evaluateIdle()) scheduleIdleAlarm();
    }

    /**
     * Looks at what is going on now: starts or ends the idle time, and ends the service when it is over.
     * @return whether it ended the service
     */
    private boolean evaluateIdle() {
        long now = SystemClock.elapsedRealtime();
        boolean active = IdleWatch.active(lastSubscriberCount > 0,
                uiListener != null && uiListener.isNaviMode(), IdleWatch.moving(lastRealPosition));
        boolean changed = idleWatch.update(now, active);
        if (idleWatch.expired(now, idleTimeoutMs())) {
            Log.i(TAG, "Nothing to do for " + new AutoStopSettings(this).minutes() + " min: ending the service");
            cancelIdleAlarm();
            // Still bound (a screen is open), stopSelf alone would leave the notification and the GPS on.
            stopForeground(STOP_FOREGROUND_REMOVE);
            gpsLink.stop();
            idleStopped = true;
            // The screen that is open would otherwise show the last fix as if it were live.
            onGpsStatusChanged(getString(R.string.gps_idle_stopped));
            stopSelf();
            return true;
        }
        if (changed) scheduleIdleAlarm();
        return false;
    }

    /**
     * The idle stop ended GPS and the notification while a screen kept the service alive; now
     * there is something to do again (a route is started, a BikeComputer connected): start the
     * service properly once more. Goes through onStartCommand, like the app opening does, so
     * the foreground notification, the GPS and the idle time come back the same way.
     */
    private void resumeIfIdleStopped() {
        if (!idleStopped) return;
        Log.i(TAG, "Something to do again after the idle stop: resuming");
        try {
            start(this);
        } catch (IllegalStateException e) {
            // Android 12+: no foreground start from the background. Only while a screen is
            // open does the service survive its idle stop at all, so this is a rare race.
            Log.w(TAG, "Could not resume the service after the idle stop", e);
        }
    }

    /** Sends the profile to the BikeComputer (null: none any more) and mirrors it to the UI. */
    private void publishProfile(@Nullable ProfileFrame frame) {
        lastProfile = frame;
        gattServer.updateProfile(frame);
        if (uiListener != null) uiListener.onProfileChanged(frame);
    }

    // ---- GPX-Route ----

    /**
     * Parst eine GPX-Datei (im Hintergrund), merkt sie sich (auch ueber einen
     * Neustart des Dienstes) und meldet die Zusammenfassung ans UI. Startet
     * die Navigation noch nicht -- das macht startRoute().
     */
    public void loadGpx(byte[] data, String displayName) {
        importGpx(data, displayName, false, null);
    }

    private enum ImportResult { LOADED, BUSY, INVALID }

    private interface ImportDone {
        /** @param message why the file is invalid ({@link ImportResult#INVALID}), else "" */
        void onDone(ImportResult result, String message);
    }

    /**
     * @param onlyIfIdle give up ({@link ImportResult#BUSY}) rather than end a navigation or test ride that
     *                   started while the file was on its way -- for a route nobody asked for just now
     * @param done       called on the main thread, when the route is in place or not
     */
    private void importGpx(byte[] data, String displayName, boolean onlyIfIdle, @Nullable ImportDone done) {
        worker.execute(() -> {
            GpxRoute result;
            try {
                result = GpxParser.parse(new ByteArrayInputStream(data), displayName);
            } catch (GpxParser.GpxException e) {
                String reason = e.localized(this);
                String msg = getString(R.string.gpx_import_failed, reason);
                mainHandler.post(() -> {
                    notifyRoute(msg, true);
                    if (done != null) done.onDone(ImportResult.INVALID, reason);
                });
                return;
            }
            final GpxRoute parsed = result;
            String summary = summarize(parsed);
            RoutePlayer parsedPlayer = new RoutePlayer(parsed);
            mainHandler.post(() -> {
                if (onlyIfIdle && routeBusy()) {
                    if (done != null) done.onDone(ImportResult.BUSY, "");
                    return;
                }
                playbackStop();
                stopRoute();
                setRoute(parsed, parsedPlayer);
                publishRoute(summary);
                // Gespeichert wird erst, wenn die Route wirklich gilt (und im Worker, in der Reihenfolge der Importe).
                worker.execute(() -> {
                    try {
                        saveRouteFile(data);
                    } catch (IOException e) {
                        // Die Route laeuft trotzdem, nur ein Neustart des Dienstes vergisst sie.
                        Log.w(TAG, "Could not save the route", e);
                    }
                });
                if (done != null) done.onDone(ImportResult.LOADED, "");
            });
        });
    }

    /** Navigation or test ride running -- a new route would end it. */
    private boolean routeBusy() {
        return navigator != null || playbackActive;
    }

    /** Beginnt die Navigation entlang der geladenen Route (Position kommt von GpsLink). */
    public void startRoute() {
        if (route == null) return;
        resumeIfIdleStopped();
        startNavigation(true);
    }

    /** @param persist merken, dass die Route aktiv ist (ueberlebt einen Neustart des Dienstes) */
    private void startNavigation(boolean persist) {
        if (route == null) return;
        navigator = new RouteNavigator(route, RouteTexts.of(this));
        if (playbackActive && player != null) {
            navigator.seekTo(player.distanceM());
        }
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(PREF_ROUTE_ACTIVE, persist).apply();
        notifyRoute(routeSummary);
        // Sofort die erste Position durchreichen, falls schon ein Fix da ist
        // (waehrend einer Testfahrt ist lastPositionState die simulierte).
        if (lastPositionState != null && lastPositionState.hasFix) {
            followRoute(lastPositionState);
        }
    }

    /** Beendet die Navigation; OsmAnd (falls aktiv) uebernimmt wieder. */
    public void stopRoute() {
        if (navigator == null) return;
        navigator = null;
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(PREF_ROUTE_ACTIVE, false).apply();
        publishProfile(null);
        gattServer.updateOverview(null);
        NavState back = lastOsmAndNav != null ? lastOsmAndNav : NavState.NONE;
        lastNavState = back;
        if (uiListener != null) uiListener.onNavState(back);
        gattServer.update(back);
        notifyRoute(routeSummary);
    }

    private void publishRoute(String summary) {
        routeSummary = summary;
        notifyRoute(summary);
    }

    private void setRoute(GpxRoute r, RoutePlayer p) {
        route = r;
        osmAndCourse = new OsmAndCourse(r);
        player = p;
        p.setEmulation(emulateHr, emulateCad, emulatePower);
        publishPlayback(null);
    }

    // ---- Testfahrt: GPX abspielen ----

    /** Start / Pause; nach dem Ende der Route startet es von vorn. */
    public void playbackToggle() {
        RoutePlayer p = player;
        if (p == null) return;
        if (!playbackActive) {
            resumeIfIdleStopped();
            playbackActive = true;
            playbackPlaying = true;
            playbackLastTickMs = SystemClock.elapsedRealtime();
            if (p.finished()) p.seek(0);
            // Laeuft die Navigation schon (mit dem Stand des echten GPS), an die
            // Startstelle der Testfahrt setzen.
            if (navigator != null) navigator.seekTo(p.distanceM());
            // Erst die simulierte Position setzen, dann ggf. die Navigation starten: sie
            // bekommt sofort diese Position statt der des echten GPS.
            emitPlaybackSample(p.step(0, true));
            if (navigator == null) {
                playbackStartedRoute = true;
                startNavigation(false);
            }
            mainHandler.postDelayed(playbackTick, PLAYBACK_TICK_MS);
        } else if (p.finished()) {
            playbackPlaying = true;
            playbackSeek(0);
        } else {
            playbackPlaying = !playbackPlaying;
            playbackLastTickMs = SystemClock.elapsedRealtime();
            emitPlaybackSample(p.step(0, playbackPlaying));
        }
    }

    /** Beendet die Testfahrt; der echte GPS-Fix gilt wieder, die Navigation endet, falls die Testfahrt sie gestartet hat. */
    public void playbackStop() {
        if (!playbackActive) return;
        playbackActive = false;
        playbackPlaying = false;
        mainHandler.removeCallbacks(playbackTick);
        if (playbackStartedRoute) {
            playbackStartedRoute = false;
            stopRoute();
        }
        PositionState real = lastRealPosition != null ? lastRealPosition : PositionState.NONE;
        lastPositionState = real;
        if (uiListener != null) uiListener.onPositionUpdate(real);
        gattServer.updatePosition(real);
        publishPlayback(null);
    }

    /** Springt an eine Stelle der Route (Meter ab Start); auch ohne laufende Testfahrt (= Startpunkt). */
    public void playbackSeek(double distM) {
        RoutePlayer p = player;
        if (p == null) return;
        p.seek(distM);
        if (!playbackActive) {
            publishPlayback(null);
            return;
        }
        if (navigator != null) navigator.seekTo(p.distanceM());
        // Das alte Profil gehoert zur Stelle vor dem Sprung.
        publishProfile(null);
        playbackLastTickMs = SystemClock.elapsedRealtime();
        emitPlaybackSample(p.step(0, playbackPlaying));
    }

    /** Puls / Trittfrequenz / Leistung emulieren, wo die GPX keine hat (bei vorhandenen ohne Wirkung). */
    public void setPlaybackEmulation(boolean heartRate, boolean cadence, boolean power) {
        emulateHr = heartRate;
        emulateCad = cadence;
        emulatePower = power;
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putBoolean(PREF_EMULATE_HR, heartRate)
                .putBoolean(PREF_EMULATE_CAD, cadence)
                .putBoolean(PREF_EMULATE_POWER, power).apply();
        RoutePlayer p = player;
        if (p == null) return;
        p.setEmulation(heartRate, cadence, power);
        if (playbackActive) {
            emitPlaybackSample(p.step(0, playbackPlaying));
        } else {
            publishPlayback(null);
        }
    }

    private void onPlaybackTick() {
        RoutePlayer p = player;
        if (!playbackActive || p == null) return;
        long now = SystemClock.elapsedRealtime();
        // Gedeckelt: nach einem Aussetzer (Doze) soll die Fahrt nicht springen.
        double dt = Math.min(5.0, (now - playbackLastTickMs) / 1000.0);
        playbackLastTickMs = now;
        RoutePlayer.Sample s = p.step(dt, playbackPlaying);
        if (playbackPlaying && p.finished()) {
            playbackPlaying = false;   // angekommen: stehen bleiben, Sitzung bleibt offen
        }
        emitPlaybackSample(s);
        mainHandler.postDelayed(playbackTick, PLAYBACK_TICK_MS);
    }

    /** Behandelt die simulierte Position wie einen GPS-Fix, nur mit Sensorwerten dazu. */
    private void emitPlaybackSample(RoutePlayer.Sample s) {
        boolean hasEle = !Double.isNaN(s.eleM);
        PositionState state = new PositionState(
                true,
                (int) Math.round(s.lat * 1e7), (int) Math.round(s.lon * 1e7),
                hasEle, hasEle ? (int) Math.round(s.eleM) : 0,
                true, (int) Math.round(s.speedMs * 100),
                true, (int) Math.round(s.bearingDeg * 100) % 36000,
                true, 50,   // "5 m genau", wie ein guter GPS-Fix
                SystemClock.elapsedRealtime(),
                // Die Uhr des BikeComputers soll richtig bleiben: echte Zeit, nicht die der GPX.
                System.currentTimeMillis(),
                s.hr >= 0, Math.max(0, s.hr), s.cad >= 0, Math.max(0, s.cad),
                // Der Hoehenverlauf der Route steht fuer das Barometer des BikeComputers
                // (der berechnet daraus seine Steigung selbst, die wird nicht gesendet).
                hasEle, hasEle ? (int) Math.round(s.eleM * 10) : 0,
                s.power >= 0, Math.max(0, s.power),
                PositionState.SIM_POSITION | PositionState.SIM_SENSORS);
        lastPositionState = state;
        if (uiListener != null) uiListener.onPositionUpdate(state);
        gattServer.updatePosition(state);
        followRoute(state);
        publishPlayback(s);
    }

    private void publishPlayback(@Nullable RoutePlayer.Sample s) {
        RoutePlayer p = player;
        GpxRoute r = route;
        if (p == null || r == null) {
            lastPlayback = null;
        } else {
            lastPlayback = new PlaybackState(r, playbackActive, playbackPlaying, p.finished(),
                    s != null ? s.distM : p.distanceM(), p.timeS(), p.durationS(),
                    s != null ? s.speedMs : 0, s != null ? s.hr : -1, s != null ? s.cad : -1,
                    s != null ? s.power : -1, s != null ? s.eleM : Double.NaN,
                    p.speedSource(), p.heartRateSource(), p.cadenceSource(), p.powerSource(),
                    p.hasHeight());
        }
        if (uiListener != null) uiListener.onPlaybackChanged(lastPlayback);
    }

    private void notifyRoute(String text) {
        notifyRoute(text, false);
    }

    private void notifyRoute(String text, boolean error) {
        if (uiListener != null) uiListener.onRouteChanged(text, navigator != null, error);
    }

    private String summarize(GpxRoute r) {
        Locale locale = Locale.getDefault();
        StringBuilder b = new StringBuilder(getString(R.string.summary_head,
                r.name.isEmpty() ? getString(R.string.route_default_name) : r.name,
                String.format(locale, "%.1f", r.totalM / 1000)));
        if (r.hasElevation()) b.append(getString(R.string.summary_ascent, r.totalAscentM()));
        if (!r.waypoints.isEmpty()) {
            b.append(getResources().getQuantityString(R.plurals.summary_waypoints,
                    r.waypoints.size(), r.waypoints.size()));
        }
        RouteTimes times = RouteTimes.of(r);
        if (times != null) {
            // Dann kommt auch die Restzeit aus der Datei statt aus der aktuellen Geschwindigkeit.
            int minutes = (int) Math.round(times.remainingS(0) / 60);
            b.append(getString(R.string.summary_time, minutes / 60, minutes % 60));
        }
        int turns = r.steps.size() - 2;   // ohne Start und Ziel
        b.append(getResources().getQuantityString(r.hasRoutingInfo ? R.plurals.summary_maneuvers_file
                : R.plurals.summary_maneuvers_track, turns, turns));
        if (!r.hasElevation()) b.append(getString(R.string.summary_no_elevation));
        return b.toString();
    }

    private void saveRouteFile(byte[] data) throws IOException {
        File f = new File(getFilesDir(), ROUTE_FILE);
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(data);
        }
    }

    /** Nach einem Neustart des Dienstes (START_STICKY) die letzte Route wieder laden. */
    private void restoreRoute() {
        File f = new File(getFilesDir(), ROUTE_FILE);
        if (!f.isFile()) return;
        boolean wasActive = getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean(PREF_ROUTE_ACTIVE, false);
        worker.execute(() -> {
            try (FileInputStream in = new FileInputStream(f)) {
                GpxRoute parsed = GpxParser.parse(in, getString(R.string.route_default_name));
                String summary = summarize(parsed);
                RoutePlayer parsedPlayer = new RoutePlayer(parsed);
                mainHandler.post(() -> {
                    setRoute(parsed, parsedPlayer);
                    routeSummary = summary;
                    if (wasActive) {
                        startRoute();
                    } else {
                        publishRoute(summary);
                    }
                });
            } catch (GpxParser.GpxException | IOException e) {
                Log.w(TAG, "Saved route not readable", e);
            }
        });
    }

    private void followRoute(PositionState state) {
        RouteNavigator nav = navigator;
        if (nav == null) return;
        double speed = state.hasSpeed ? state.speedCms / 100.0 : -1;
        RouteNavigator.Result r = nav.onFix(state.latitudeE7 / 1e7, state.longitudeE7 / 1e7,
                speed, accuracyM(state), gattServer.maxPayload());
        if (r.overviewChanged) {
            // Erst die Uebersicht bereitstellen, dann der Nav-Frame mit ihrer Revision:
            // der BikeComputer liest, sobald er die neue Revision sieht.
            overviewRevision = overviewRevision % 255 + 1;
            byte[] overview = OverviewFrameEncoder.encode(nav.overview(), overviewRevision);
            gattServer.updateOverview(overview);
            Log.i(TAG, "Route overview revision " + overviewRevision + ": "
                    + nav.overview().waypointsAhead().size() + " waypoints, "
                    + nav.overview().climbsAhead().size() + " climbs ahead, " + overview.length + " bytes");
        }
        NavState navState = r.nav.withOverviewRevision(overviewRevision);
        lastNavState = navState;
        if (uiListener != null) uiListener.onNavState(navState);
        gattServer.update(navState);
        if (r.profile != null) {
            publishProfile(r.profile);
        } else if (r.clearProfile) {
            publishProfile(null);
        }
    }

    public void retrySubscribe() {
        osmAndLink.retrySubscribe();
    }

    // ---- Geplante Routen vom BikeLog-Dienst ----

    private void onPlannedTick() {
        mainHandler.postDelayed(plannedTick, PLANNED_INTERVAL_MS);
        checkPlannedRoute();
    }

    /**
     * Asks the BikeLog service for a newly marked route and loads it (without starting it). Does nothing
     * while a check is under way, while address or token are missing, and -- the new route would end
     * it -- while a navigation or test ride is running; then the next interval looks again.
     */
    public void checkPlannedRoute() {
        if (plannedCheckRunning) return;
        PlannedRouteSettings settings = new PlannedRouteSettings(this);
        PlannedRouteClient client = settings.client();
        if (client == null) {
            publishPlannedStatus(getString(R.string.planned_off), false);
            return;
        }
        if (routeBusy()) {
            publishPlannedStatus(getString(R.string.planned_busy), false);
            return;
        }
        plannedCheckRunning = true;
        plannedCheckedAtMs = SystemClock.elapsedRealtime();
        publishPlannedStatus(getString(R.string.planned_checking), false);
        String loaded = settings.loadedRevision();
        String confirmed = settings.confirmedRevision();
        netWorker.execute(() -> {
            try {
                PlannedRouteClient.Check check = client.check(loaded);
                if (check.kind == PlannedRouteClient.Kind.NEW && !check.info.revision.equals(loaded)) {
                    PlannedRouteClient.Info info = check.info;
                    byte[] data = client.download(info);
                    mainHandler.post(() -> importPlanned(client, settings, info, data));
                    return;
                }
                // Nothing to load. A confirmation that failed after the last load is still owed.
                if (check.kind != PlannedRouteClient.Kind.NONE && loaded != null && !loaded.equals(confirmed)) {
                    client.confirm(loaded);
                    settings.setConfirmedRevision(loaded);
                }
                String status = stamped(getString(check.kind == PlannedRouteClient.Kind.NONE
                        ? R.string.planned_none : R.string.planned_unchanged));
                mainHandler.post(() -> finishPlannedCheck(status, false));
            } catch (PlannedRouteClient.FetchException e) {
                Log.w(TAG, "Planned route: " + e.reason + " " + e.getMessage());
                String status = stamped(plannedFailure(e));
                mainHandler.post(() -> finishPlannedCheck(status, true));
            } catch (RuntimeException e) {
                // Whatever it is, the checks must not stop for good (plannedCheckRunning).
                Log.e(TAG, "Planned route: unexpected", e);
                String status = stamped(getString(R.string.planned_bad_response));
                mainHandler.post(() -> finishPlannedCheck(status, true));
            }
        });
    }

    /** The file is here (main thread): load it, remember its revision, tell the rider, tell the service. */
    private void importPlanned(PlannedRouteClient client, PlannedRouteSettings settings,
                               PlannedRouteClient.Info info, byte[] data) {
        String name = info.name.isEmpty() ? getString(R.string.route_default_name) : info.name;
        importGpx(data, name, true, (result, message) -> {
            switch (result) {
                case LOADED:
                    // Not before the route is in: a failed parse is tried again, not confirmed.
                    settings.setLoadedRevision(info.revision);
                    notifyPlannedRouteLoaded(name);
                    publishPlannedStatus(stamped(getString(R.string.planned_loaded, name)), false);
                    confirmPlanned(client, settings, info.revision, name, data);
                    break;
                case BUSY:
                    // Started while the file came in; the revision is not remembered, so it comes again.
                    finishPlannedCheck(getString(R.string.planned_busy), false);
                    break;
                default:
                    finishPlannedCheck(stamped(getString(R.string.planned_import_failed, name, message)), true);
            }
        });
    }

    private void confirmPlanned(PlannedRouteClient client, PlannedRouteSettings settings, String revision,
                                String name, byte[] data) {
        netWorker.execute(() -> {
            String status;
            boolean error = false;
            try {
                // false: a newer revision exists already (409) -- the next check brings it, nothing to retry.
                client.confirm(revision);
                settings.setConfirmedRevision(revision);
                status = stamped(settings.sendToOsmAnd()
                        ? getString(sendToOsmAnd(data, name) ? R.string.planned_loaded_osmand
                                : R.string.planned_loaded_no_osmand, name)
                        : getString(R.string.planned_loaded, name));
            } catch (PlannedRouteClient.FetchException e) {
                Log.w(TAG, "Planned route: confirmation failed: " + e.reason + " " + e.getMessage());
                status = stamped(getString(R.string.planned_confirm_failed, name));
                error = true;
            } catch (RuntimeException e) {
                Log.e(TAG, "Planned route: unexpected", e);
                status = stamped(getString(R.string.planned_confirm_failed, name));
                error = true;
            }
            String s = status;
            boolean err = error;
            mainHandler.post(() -> finishPlannedCheck(s, err));
        });
    }

    /**
     * Puts the route into OsmAnd's track list, shown on the map. Not started as a navigation: that is
     * up to the rider ({@link #startRouteInOsmAnd()}). Blocks (file, OsmAnd's answer): netWorker only.
     */
    private boolean sendToOsmAnd(byte[] data, String name) {
        File file = fileForOsmAnd(data, name);
        return file != null && osmAndLink.importGpx(file, file.getName());
    }

    /** Writes the route where OsmAnd can be given it (see res/xml/file_paths.xml); null if that fails. */
    @Nullable
    private File fileForOsmAnd(byte[] data, String name) {
        // The name becomes a file name, in our cache and in OsmAnd.
        String safe = name.replaceAll("[^\\p{L}\\p{N} ._-]", "_").trim();
        if (safe.length() > 60) safe = safe.substring(0, 60);
        if (safe.isEmpty()) safe = getString(R.string.route_default_name);
        File dir = new File(getCacheDir(), "osmand");
        File[] old = dir.listFiles();
        if (old != null) {
            for (File f : old) f.delete();   // OsmAnd has copied the last one by now
        }
        File file = new File(dir, safe + ".gpx");
        try {
            if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("cannot create " + dir);
            try (FileOutputStream out = new FileOutputStream(file)) {
                out.write(data);
            }
            return file;
        } catch (IOException e) {
            Log.w(TAG, "Could not write the route for OsmAnd", e);
            return null;
        }
    }

    /** To bring OsmAnd to the front before {@link #startRouteInOsmAnd()}; null if it is not installed. */
    @Nullable
    public Intent osmAndLaunchIntent() {
        return osmAndLink.launchIntent();
    }

    /**
     * Starts the loaded route as a navigation in OsmAnd as soon as OsmAnd's map is in front (the activity
     * has just opened it, see {@link OsmAndStarter} for why). OsmAnd's data then reaches the BikeComputer,
     * so a navigation or test ride of our own ends (it would take precedence).
     */
    public void startRouteInOsmAnd() {
        GpxRoute r = route;
        if (r == null || osmAndStarting) return;
        osmAndStarting = true;
        String name = r.name.isEmpty() ? getString(R.string.route_default_name) : r.name;
        publishPlannedStatus(getString(R.string.planned_osmand_opening), false);
        netWorker.execute(() -> {
            OsmAndStarter.Result result = OsmAndStarter.Result.REFUSED;
            try {
                byte[] data = Files.readAllBytes(new File(getFilesDir(), ROUTE_FILE).toPath());
                File file = fileForOsmAnd(data, name);
                if (file != null) result = startInOsmAnd(file);
            } catch (IOException e) {
                Log.w(TAG, "Could not read the saved route", e);
            } catch (InterruptedException e) {
                return;         // the service ends
            }
            OsmAndStarter.Result outcome = result;
            mainHandler.post(() -> finishOsmAndStart(outcome, name));
        });
    }

    /** Blocks until OsmAnd navigates or it is given up: netWorker only. */
    private OsmAndStarter.Result startInOsmAnd(File file) throws InterruptedException {
        return OsmAndStarter.start(new OsmAndStarter.OsmAnd() {
            @Override
            public boolean isMapVisible() {
                return osmAndLink.isMapVisible();
            }

            @Override
            public boolean navigate() {
                return osmAndLink.navigateGpx(file, file.getName());
            }
        }, new OsmAndStarter.Clock() {
            @Override
            public long nowMs() {
                return SystemClock.elapsedRealtime();
            }

            @Override
            public void sleep(long ms) throws InterruptedException {
                Thread.sleep(ms);
            }
        });
    }

    private void finishOsmAndStart(OsmAndStarter.Result result, String name) {
        osmAndStarting = false;
        if (result == OsmAndStarter.Result.STARTED) {
            playbackStop();
            stopRoute();
            publishPlannedStatus(stamped(getString(R.string.planned_osmand_started, name)), false);
            return;
        }
        String message = getString(result == OsmAndStarter.Result.NOT_VISIBLE
                ? R.string.planned_osmand_not_visible : R.string.planned_osmand_failed);
        publishPlannedStatus(stamped(message), true);
        // OsmAnd is in front now, the status line is not: say it where the rider is looking.
        Toast.makeText(this, message, Toast.LENGTH_LONG).show();
    }

    private void finishPlannedCheck(String status, boolean error) {
        plannedCheckRunning = false;
        publishPlannedStatus(status, error);
    }

    private void publishPlannedStatus(String status, boolean error) {
        lastPlannedStatus = status;
        lastPlannedError = error;
        if (uiListener != null) uiListener.onPlannedRouteStatus(status, error);
    }

    private String plannedFailure(PlannedRouteClient.FetchException e) {
        switch (e.reason) {
            case BAD_URL:
                return getString(R.string.planned_bad_url);
            case UNAUTHORIZED:
                return getString(R.string.planned_unauthorized, e.status);
            case NETWORK:
                return getString(R.string.planned_network, e.getMessage());
            case SERVER:
                return getString(R.string.planned_server, e.status);
            case TOO_LARGE:
                return getString(R.string.planned_too_large);
            case CHECKSUM:
                return getString(R.string.planned_checksum);
            default:
                return getString(R.string.planned_bad_response);
        }
    }

    /** "14:32 · message": when the service was last asked. */
    private static String stamped(String message) {
        return DateFormat.getTimeInstance(DateFormat.SHORT).format(new Date()) + " · " + message;
    }

    private void notifyPlannedRouteLoaded(String name) {
        PendingIntent open = PendingIntent.getActivity(
                this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        Notification notification = new NotificationCompat.Builder(this, ROUTES_CHANNEL_ID)
                .setContentTitle(getString(R.string.notif_route_title))
                .setContentText(getString(R.string.notif_route_text, name))
                .setSmallIcon(R.drawable.ic_notification)
                .setContentIntent(open)
                .setAutoCancel(true)
                .build();
        getSystemService(NotificationManager.class).notify(ROUTE_NOTIFICATION_ID, notification);
    }

    // ---- OsmAndLink.Listener ----

    @Override
    public void onStatusChanged(String status, OsmAndLink.Status kind) {
        lastStatus = status;
        lastStatusKind = kind;
        if (uiListener != null) uiListener.onStatusChanged(status, kind);
    }

    @Override
    public void onNavState(NavState state) {
        lastOsmAndNav = state;
        if (navigator != null) {
            // Eine aktive GPX-Route hat Vorrang vor OsmAnd.
            return;
        }
        if (osmAndCourse != null) state = osmAndCourse.addTo(state);
        lastNavState = state;
        if (uiListener != null) uiListener.onNavState(state);
        gattServer.update(state);
    }

    // ---- GpsLink.Listener ----

    @Override
    public void onGpsStatusChanged(String status) {
        lastGpsStatus = status;
        if (uiListener != null) uiListener.onGpsStatusChanged(status);
    }

    @Override
    public void onPositionUpdate(PositionState state) {
        lastRealPosition = state;
        evaluateIdle();
        // Waehrend einer Testfahrt gilt die simulierte Position, nicht der echte Fix.
        if (playbackActive) return;
        lastPositionState = state;
        if (uiListener != null) uiListener.onPositionUpdate(state);
        gattServer.updatePosition(state);
        if (!state.hasFix) return;
        followRoute(state);
        if (navigator == null && osmAndCourse != null && lastOsmAndNav != null && lastOsmAndNav.navigating) {
            osmAndCourse.onFix(state.latitudeE7 / 1e7, state.longitudeE7 / 1e7,
                    state.hasSpeed ? state.speedCms / 100.0 : -1, accuracyM(state));
        }
    }

    private static double accuracyM(PositionState state) {
        return state.hasAccuracy ? state.accuracyMx10 / 10.0 : -1;
    }

    // ---- BikeComputerGattServer.Listener ----

    @Override
    public void onSubscriberCountChanged(int count) {
        lastSubscriberCount = count;
        if (count > 0) resumeIfIdleStopped();
        evaluateIdle();
        if (uiListener != null) uiListener.onSubscriberCountChanged(count);
    }

    @Override
    public void onError(String message) {
        lastBleError = message;
        if (uiListener != null) uiListener.onBleError(message);
    }

    // ---- Foreground-Notification ----

    private void createNotificationChannel() {
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID, getString(R.string.notif_channel_name), NotificationManager.IMPORTANCE_LOW);
        channel.setDescription(getString(R.string.notif_channel_desc));
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(channel);

        // Einmalige Meldung ("Route geladen"), nicht die Dauerbenachrichtigung: darf sich bemerkbar machen.
        NotificationChannel routes = new NotificationChannel(
                ROUTES_CHANNEL_ID, getString(R.string.notif_route_channel_name), NotificationManager.IMPORTANCE_DEFAULT);
        routes.setDescription(getString(R.string.notif_route_channel_desc));
        nm.createNotificationChannel(routes);
    }

    private void startForegroundNotification() {
        Intent stopIntent = new Intent(this, TrailBridgeService.class).setAction(ACTION_STOP);
        PendingIntent stopPendingIntent = PendingIntent.getService(
                this, 0, stopIntent, PendingIntent.FLAG_IMMUTABLE);

        Notification notification = new NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle(getString(R.string.notif_title))
                .setContentText(getString(R.string.notif_text))
                .setSmallIcon(R.drawable.ic_notification)
                .setOngoing(true)
                .addAction(0, getString(R.string.notif_stop), stopPendingIntent)
                .build();

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            int types = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE;
            // Claiming the "location" FGS type without already holding the
            // underlying dangerous permission throws SecurityException --
            // observed in practice on a START_STICKY restart (e.g. right
            // after adb install -r, or any OS-triggered restart) that races
            // ahead of MainActivity's permission dialog. Leave the type out
            // until it's actually granted; onStartCommand() re-runs this on
            // every TrailBridgeService.start() call (see MainActivity ->
            // startAndBindService() after the permission grant), so it
            // upgrades itself the moment the user grants it, no separate
            // wiring needed.
            if (hasLocationPermission()) {
                types |= ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION;
            }
            startForeground(NOTIFICATION_ID, notification, types);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }

    private boolean hasLocationPermission() {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
    }

    // ---- Hilfsfunktion fuer MainActivity ----

    public static void start(Context context) {
        Intent intent = new Intent(context, TrailBridgeService.class);
        context.startForegroundService(intent);
    }
}
