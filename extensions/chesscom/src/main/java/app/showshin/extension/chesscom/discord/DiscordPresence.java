package app.showshin.extension.chesscom.discord;

import android.app.Activity;
import android.app.Application;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Locale;

import app.showshin.extension.chesscom.Features;
import app.showshin.extension.chesscom.Utils;
import app.showshin.extension.chesscom.settings.Strings;

/**
 * What the rest of the app talks to: starts and stops the Discord session and names the screen that
 * is open. The activity comes from the app's own screen names, so nothing here depends on
 * chess.com's internals.
 */
public final class DiscordPresence {
    /** Discord takes about five presence updates in twenty seconds; a game needs far fewer. */
    private static final int WINDOW_MS = 20_000;
    private static final int MAX_IN_WINDOW = 5;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Deque<Long> SENT = new ArrayDeque<>();
    private static final Runnable DELAYED = () -> {
        scheduled = false;
        send();
    };

    private static final long BACKGROUND_DELAY_MS = 30_000;
    private static int started;
    private static final Runnable BACKGROUND = DiscordPresence::onAppBackgrounded;

    public static void onAppBackgrounded() {
        stop();
    }

    static void onGameChanged() {
        MAIN.post(DiscordPresence::send);
    }

    private static Application application;
    private static DiscordGateway gateway;
    private static String details = "";
    private static long sessionStart;
    private static boolean scheduled;
    private static String lastSent = "";

    private DiscordPresence() {}

    /** Called once from MainApplication.onCreate. */
    public static void install(Application app) {
        if (application != null || app == null) return;
        application = app;
        app.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
            @Override public void onActivityStarted(Activity a) {
                started++;
                MAIN.removeCallbacks(BACKGROUND);
            }
            @Override public void onActivityStopped(Activity a) {
                if (--started <= 0) {
                    started = 0;
                    MAIN.postDelayed(BACKGROUND, BACKGROUND_DELAY_MS);
                }
            }
            @Override public void onActivityCreated(Activity a, android.os.Bundle b) {}
            @Override public void onActivityResumed(Activity a) {}
            @Override public void onActivityPaused(Activity a) {}
            @Override public void onActivitySaveInstanceState(Activity a, android.os.Bundle b) {}
            @Override public void onActivityDestroyed(Activity a) {}
        });
        sessionStart = System.currentTimeMillis();
        try {
            refresh();
        } catch (Throwable failure) {
            Utils.logError("Discord could not start", failure);
        }
    }

    /** Named by the activity tracker, when a screen is opened. */
    public static void onActivityResumed(Activity activity) {
        if (activity == null || !active()) return;
        DiscordGateway g = gateway;
        if (g == null || !g.isRunning()) {
            if (g != null && g.refused()) return;
            refresh();
            return;
        }
        details = detailsFor(activity.getClass().getName());
        if (!"Playing a game".equals(details)) LiveGame.clear();
        send();
    }

    /** Re-reads the settings: connected, switched on, or neither. Safe to call any time. */
    public static void refresh() {
        if (application == null) {
            android.content.Context ctx = Utils.context();
            if (ctx instanceof Application) {
                application = (Application) ctx;
            } else {
                return;
            }
        }
        if (!active()) {
            stop();
            return;
        }
        Activity top = Utils.topActivity();
        if (top != null) details = detailsFor(top.getClass().getName());
        else if (details.isEmpty()) details = "Browsing Chess.com";
        DiscordGateway current = gateway;
        if (current == null || !current.isRunning()) {
            sessionStart = System.currentTimeMillis();
            lastSent = "";
            gateway = new DiscordGateway(application);
            gateway.start();
        }
        send();
    }

    /** "Connected", "Connecting", "Reconnecting" or "Not connected". */
    public static String state() {
        DiscordGateway current = gateway;
        if (!active() || current == null) return "Not connected";
        return current.state();
    }

    /** The Discord account's own name, when Discord told us. */
    public static String userName() {
        DiscordGateway current = gateway;
        String name = current == null ? "" : current.userName();
        return name.isEmpty() ? DiscordAuth.userName() : name;
    }

    private static void stop() {
        DiscordGateway current = gateway;
        gateway = null;
        details = "";
        lastSent = "";
        if (current != null) current.stop();
        synchronized (SENT) {
            SENT.clear();
        }
        scheduled = false;
        MAIN.removeCallbacks(DELAYED);
    }

    private static boolean active() {
        if (application == null) {
            android.content.Context ctx = Utils.context();
            if (ctx instanceof Application) {
                application = (Application) ctx;
            }
        }
        return application != null
            && Features.discordPatched()
            && Features.isEnabled(Features.DISCORD)
            && DiscordApp.configured(application)
            && DiscordAuth.linked();
    }

    private static void send() {
        DiscordGateway current = gateway;
        JSONObject presence = presence();
        if (current == null || presence == null) return;
        if (!current.isReady()) {
            // Kept by the gateway and sent as soon as Discord accepts the session.
            current.sendPresence(presence);
            return;
        }
        String json = presence.toString();
        if (json.equals(lastSent)) return;
        long now = System.currentTimeMillis();
        synchronized (SENT) {
            while (!SENT.isEmpty() && now - SENT.peekFirst() >= WINDOW_MS) SENT.pollFirst();
            if (SENT.size() >= MAX_IN_WINDOW) {
                if (!scheduled) {
                    scheduled = true;
                    long when = SENT.peekFirst() + WINDOW_MS - now + 100;
                    MAIN.postDelayed(DELAYED, Math.max(100, when));
                }
                return;
            }
            SENT.addLast(now);
        }
        lastSent = json;
        current.sendPresence(presence);
    }

    private static JSONObject presence() {
        try {
            JSONObject activity = new JSONObject();
            activity.put("name", DiscordApp.NAME);
            activity.put("type", 0);
            String game = LiveGame.line();
            if (!game.isEmpty()) {
                activity.put("details", game);
            } else if (!details.isEmpty()) {
                activity.put("details", Strings.t(details));
            }
            activity.put("application_id", DiscordApp.clientId(application));
            if (sessionStart > 0) {
                JSONObject timestamps = new JSONObject();
                timestamps.put("start", sessionStart);
                activity.put("timestamps", timestamps);
            }
            String user = DiscordSettings.chessComUser();
            ChessComProfile.refresh(user, () -> MAIN.post(DiscordPresence::send));
            if (!user.isEmpty()) {
                String elo = ChessComProfile.rating();
                activity.put("state", elo.isEmpty() ? user : user + " (" + elo + ")");

                JSONObject party = new JSONObject();
                party.put("id", "chess-" + user.toLowerCase(Locale.ROOT));
                activity.put("party", party);

                String profile = "https://www.chess.com/member/" + user;
                String challenge = "https://www.chess.com/play/online/new?opponent=" + user;
                String watch = LiveGame.watchUrl();
                String secondLabel = watch.isEmpty() ? "Challenge" : "Watch";
                String secondUrl = watch.isEmpty() ? challenge : watch;
                activity.put("buttons", new JSONArray()
                             .put(Strings.t("View Profile"))
                             .put(Strings.t(secondLabel)));
                activity.put("metadata", new JSONObject().put("button_urls",
                    new JSONArray().put(profile).put(secondUrl)));
            }
            JSONArray activities = new JSONArray();
            activities.put(activity);

            JSONObject payload = new JSONObject();
            payload.put("activities", activities);
            payload.put("afk", false);
            payload.put("since", JSONObject.NULL);
            payload.put("status", DiscordSettings.status());
            return payload;
        } catch (Throwable failure) {
            Utils.logError("Discord presence could not be built", failure);
            return null;
        }
    }

    /** What friends read, from the name of the screen that is open. */
    private static String detailsFor(String className) {
        String name = className == null ? "" : className.toLowerCase(Locale.ROOT);
        if (name.contains("showshin.extension.chesscom")) return "Setting up Chess";
        if (name.contains("review") || name.contains("analysis")) return "Analyzing a game";
        if (name.contains("puzzle")) return "Solving puzzles";
        if (name.contains("lesson") || name.contains("course")) return "In a lesson";
        if (name.contains("tournament")) return "In a tournament";
        if (name.contains("game") && !name.contains("games")) return "Playing a game";
        if (name.contains("news") || name.contains("article") || name.contains("video")) {
            return "Reading chess news";
        }
        return "Browsing Chess.com";
    }
}
