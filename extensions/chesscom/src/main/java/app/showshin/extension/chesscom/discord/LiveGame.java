package app.showshin.extension.chesscom.discord;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import app.showshin.extension.chesscom.Utils;

/** The live game on screen, read from the game screen's own state. */
public final class LiveGame {
    private static volatile String line = "";
    private static Field setupField;

    private LiveGame() {}

    /** The line for the activity, or "" when no game is known or it is switched off. */
    static String line() {
        return DiscordSettings.showOpponent() ? line : "";
    }

    static void clear() {
        if (line.isEmpty()) return;
        line = "";
        DiscordPresence.onGameChanged();
    }

    /** Called by the patch at the start of RealGameViewModel$playersV6$1.invokeSuspend. */
    public static void onPlayers(Object lambda) {
        try {
            Object[] users = users(field(lambda, "L$0"));
            if (users == null) return;
            String topName = text(users[0], "getUsername");
            String bottomName = text(users[1], "getUsername");
            if (topName.isEmpty() || bottomName.isEmpty()) return;

            String me = DiscordSettings.chessComUser();
            boolean topMine = flag(users[0], "isMyUser") || topName.equalsIgnoreCase(me);
            boolean bottomMine = flag(users[1], "isMyUser") || bottomName.equalsIgnoreCase(me);

            String text;
            if (topMine || bottomMine) {
                Object rival = topMine ? users[1] : users[0];
                String name = topMine ? bottomName : topName;
                int rating = number(rival, "getRating");
                text = "Playing vs " + name + (rating > 0 ? " (" + rating + ")" : "");
            } else {
                text = "Watching " + topName + " vs " + bottomName;
            }
            String mode = modeFor(seconds(lambda));
            if (!mode.isEmpty()) text = text + " • " + mode;

            if (text.equals(line)) return;
            line = text;
            DiscordPresence.onGameChanged();
        } catch (Throwable failure) {
            Utils.logError("Discord could not read the game", failure);
        }
    }

    private static String modeFor(long seconds) {
        if (seconds <= 0) return "";
        if (seconds < 180) return "Bullet";
        if (seconds < 600) return "Blitz";
        return "Rapid";
    }

    private static long seconds(Object lambda) {
        try {
            Object vm = field(lambda, "this$0");
            if (setupField == null) {
                for (Field f : vm.getClass().getDeclaredFields()) {
                    try {
                        f.getType().getMethod("getGameTime");
                    } catch (NoSuchMethodException skip) {
                        continue;
                    }
                    f.setAccessible(true);
                    setupField = f;
                    break;
                }
            }
            if (setupField == null) return 0;
            Object setup = setupField.get(vm);
            Object time = setup.getClass().getMethod("getGameTime").invoke(setup);
            Object secs = time.getClass().getMethod("getSecPerGame").invoke(time);
            return secs instanceof Number ? ((Number) secs).longValue() : 0;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static Object[] users(Object players) throws Exception {
        if (players == null) return null;
        Object[] found = new Object[2];
        int count = 0;
        for (Field f : players.getClass().getDeclaredFields()) {
            if (count == 2) break;
            if (!f.getType().getSimpleName().equals("UserInfo")) continue;
            f.setAccessible(true);
            found[count++] = f.get(players);
        }
        return count == 2 && found[0] != null && found[1] != null ? found : null;
    }

    private static Object field(Object owner, String name) throws Exception {
        Field f = owner.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(owner);
    }

    private static Object call(Object owner, String name) {
        try {
            Method m = owner.getClass().getMethod(name);
            return m.invoke(owner);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String text(Object owner, String name) {
        Object v = call(owner, name);
        return v == null ? "" : v.toString().trim();
    }

    private static boolean flag(Object owner, String name) {
        return Boolean.TRUE.equals(call(owner, name));
    }

    private static int number(Object owner, String name) {
        Object v = call(owner, name);
        return v instanceof Number ? ((Number) v).intValue() : 0;
    }
}
