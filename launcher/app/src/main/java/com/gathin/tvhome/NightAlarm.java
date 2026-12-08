package com.gathin.tvhome;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Locale;

/**
 * The Compagnon alarm clock (with the night screen, NightActivity). Kept in the launcher's preferences:
 * - a usual alarm: a time and days of the week (7:30 Monday to Friday at first);
 * - a one-off alarm (a date and time, "demain à 8h"), and a snooze, which also is one-off;
 * - a skipped date: the usual alarm does not ring that day ("pas de réveil demain").
 * The next one is set with AlarmManager.setAlarmClock, 5 minutes early for the dawn, and set again at boot
 * (NightBootReceiver), whenever the home screen comes back, and after each change.
 */
final class NightAlarm {
    static final long DAWN_MS = 5 * 60_000L;
    static final String EXTRA_AT = "alarm_at";
    static final String EXTRA_NO_DAWN = "no_dawn";
    private static final String PREFS = "reveil";
    // Days: bit 0 = Monday ... bit 6 = Sunday.
    static final int WEEKDAYS = 0b0011111, WEEKEND = 0b1100000, EVERY_DAY = 0b1111111;

    private NightAlarm() {}

    static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static int dayBit(Calendar cal) {
        int d = cal.get(Calendar.DAY_OF_WEEK);   // Sunday = 1
        return 1 << ((d + 5) % 7);
    }

    private static String ymd(Calendar cal) {
        return new SimpleDateFormat("yyyyMMdd", Locale.ROOT).format(cal.getTime());
    }

    /** The next usual alarm after {@code from}, or 0 if it is off. */
    private static long nextUsual(Context c, long from) {
        SharedPreferences p = prefs(c);
        if (!p.getBoolean("on", true)) return 0;
        int days = p.getInt("days", WEEKDAYS);
        if (days == 0) return 0;
        String skip = p.getString("skip", "");
        Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(from);
        cal.set(Calendar.HOUR_OF_DAY, p.getInt("h", 7));
        cal.set(Calendar.MINUTE, p.getInt("m", 30));
        cal.set(Calendar.SECOND, 0);
        cal.set(Calendar.MILLISECOND, 0);
        for (int i = 0; i < 9; i++) {
            if (cal.getTimeInMillis() > from && (days & dayBit(cal)) != 0 && !skip.equals(ymd(cal))) {
                return cal.getTimeInMillis();
            }
            cal.add(Calendar.DAY_OF_MONTH, 1);
        }
        return 0;
    }

    /** {time, noDawn ? 1 : 0} of the next alarm, or null. */
    static long[] next(Context c) {
        long now = System.currentTimeMillis();
        SharedPreferences p = prefs(c);
        long once = p.getLong("once", 0), snooze = p.getLong("snooze", 0);
        long usual = nextUsual(c, now);
        long best = 0;
        boolean noDawn = false;
        for (long[] cand : new long[][]{{usual, 0}, {once > now ? once : 0, 0}, {snooze > now ? snooze : 0, 1}}) {
            if (cand[0] > 0 && (best == 0 || cand[0] < best)) {
                best = cand[0];
                noDawn = cand[1] == 1;
            }
        }
        return best == 0 ? null : new long[]{best, noDawn ? 1 : 0};
    }

    /** Weekdays 8:30 → 16:30: the screen is off (Robin is out). */
    static final int OFF_FROM = 8 * 60 + 30, OFF_TO = 16 * 60 + 30;

    /** The end of today's off time, if now is inside it on a weekday; else 0. */
    static long offUntil() {
        Calendar cal = Calendar.getInstance();
        int min = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE);
        if ((WEEKDAYS & dayBit(cal)) == 0 || min < OFF_FROM || min >= OFF_TO) return 0;
        cal.set(Calendar.HOUR_OF_DAY, OFF_TO / 60);
        cal.set(Calendar.MINUTE, OFF_TO % 60);
        cal.set(Calendar.SECOND, 0);
        cal.set(Calendar.MILLISECOND, 0);
        return cal.getTimeInMillis();
    }

    private static void scheduleDayOff(Context c, AlarmManager am) {
        Calendar cal = Calendar.getInstance();
        cal.set(Calendar.HOUR_OF_DAY, OFF_FROM / 60);
        cal.set(Calendar.MINUTE, OFF_FROM % 60);
        cal.set(Calendar.SECOND, 0);
        cal.set(Calendar.MILLISECOND, 0);
        for (int i = 0; i < 8 && (cal.getTimeInMillis() <= System.currentTimeMillis() || (WEEKDAYS & dayBit(cal)) == 0); i++) {
            cal.add(Calendar.DAY_OF_MONTH, 1);
        }
        Intent i = new Intent(c, NightReceiver.class).setAction(NightReceiver.ACTION_DAY_OFF);
        PendingIntent pi = PendingIntent.getBroadcast(c, 9, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, cal.getTimeInMillis(), pi);
    }

    static void schedule(Context c) {
        AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        scheduleDayOff(c, am);
        Intent i = new Intent(c, NightActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        long[] n = next(c);
        if (n == null) {
            am.cancel(PendingIntent.getActivity(c, 7, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE));
            return;
        }
        i.putExtra(EXTRA_AT, n[0]).putExtra(EXTRA_NO_DAWN, n[1] == 1);
        PendingIntent pi = PendingIntent.getActivity(c, 7, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        long trigger = n[1] == 1 ? n[0] : Math.max(System.currentTimeMillis() + 1000, n[0] - DAWN_MS);
        PendingIntent show = PendingIntent.getActivity(c, 8, new Intent(c, NightActivity.class),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        try {
            am.setAlarmClock(new AlarmManager.AlarmClockInfo(trigger, show), pi);
        } catch (SecurityException e) {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, trigger, pi);
        }
    }

    /** After it rang (stopped): one-off and snooze are used up. */
    static void done(Context c, long at) {
        SharedPreferences p = prefs(c);
        SharedPreferences.Editor e = p.edit();
        if (p.getLong("once", 0) <= at + 1000) e.remove("once");
        e.remove("snooze");
        e.apply();
        schedule(c);
    }

    static void snooze(Context c, int minutes) {
        prefs(c).edit().putLong("snooze", System.currentTimeMillis() + minutes * 60_000L).apply();
        schedule(c);
    }

    /** "07:30", or "" when there is none. */
    static String nextLabel(Context c) {
        long[] n = next(c);
        if (n == null) return "";
        return new SimpleDateFormat("HH:mm", Locale.FRANCE).format(n[0]);
    }

    /** For the AI's instructions: the alarm settings in one French sentence. */
    static String describe(Context c) {
        SharedPreferences p = prefs(c);
        StringBuilder sb = new StringBuilder("Réveil habituel : ");
        int days = p.getInt("days", WEEKDAYS);
        if (!p.getBoolean("on", true) || days == 0) sb.append("aucun");
        else sb.append(String.format(Locale.FRANCE, "%02d:%02d ", p.getInt("h", 7), p.getInt("m", 30)))
                .append(days == WEEKDAYS ? "du lundi au vendredi" : days == EVERY_DAY ? "tous les jours"
                        : days == WEEKEND ? "le week-end" : "certains jours");
        long once = p.getLong("once", 0);
        if (once > System.currentTimeMillis()) {
            sb.append(" ; réveil ponctuel le ").append(new SimpleDateFormat("EEEE d MMMM 'à' HH:mm", Locale.FRANCE).format(once));
        }
        String skip = p.getString("skip", "");
        if (!skip.isEmpty()) sb.append(" ; réveil habituel sauté le ").append(skip.substring(6)).append('/').append(skip.substring(4, 6));
        long[] n = next(c);
        sb.append(n == null ? " ; prochain réveil : aucun." : " ; prochain réveil : "
                + new SimpleDateFormat("EEEE d MMMM 'à' HH:mm", Locale.FRANCE).format(n[0]) + ".");
        return sb.toString();
    }

    /**
     * An alarm action from the AI (Compagnon tools). Returns null when done, else a short French error.
     * set_alarm {heure "HH:MM", jours "semaine|tous_les_jours|week-end|une_fois", date "AAAA-MM-JJ"}
     * skip_next_alarm {} · cancel_alarm {quoi "tout|une_fois|habituel"}
     */
    static String apply(Context c, JSONObject a) {
        SharedPreferences p = prefs(c);
        SharedPreferences.Editor e = p.edit();
        switch (a.optString("type")) {
            case "set_alarm": {
                String[] hm = a.optString("heure").trim().replace('h', ':').replace('H', ':').split(":");
                int h, m;
                try {
                    h = Integer.parseInt(hm[0].trim());
                    m = hm.length > 1 && !hm[1].trim().isEmpty() ? Integer.parseInt(hm[1].trim()) : 0;
                } catch (NumberFormatException ex) {
                    return "Heure de réveil illisible.";
                }
                if (h < 0 || h > 23 || m < 0 || m > 59) return "Heure de réveil impossible.";
                String jours = a.optString("jours", "une_fois");
                if ("une_fois".equals(jours)) {
                    Calendar cal = Calendar.getInstance();
                    String date = a.optString("date", "");
                    if (date.matches("\\d{4}-\\d{2}-\\d{2}")) {
                        cal.set(Integer.parseInt(date.substring(0, 4)), Integer.parseInt(date.substring(5, 7)) - 1,
                                Integer.parseInt(date.substring(8, 10)));
                    }
                    cal.set(Calendar.HOUR_OF_DAY, h);
                    cal.set(Calendar.MINUTE, m);
                    cal.set(Calendar.SECOND, 0);
                    cal.set(Calendar.MILLISECOND, 0);
                    if (cal.getTimeInMillis() <= System.currentTimeMillis()) cal.add(Calendar.DAY_OF_MONTH, 1);
                    e.putLong("once", cal.getTimeInMillis());
                    // A one-off on a usual day replaces that day's usual alarm.
                    if (p.getBoolean("on", true) && (p.getInt("days", WEEKDAYS) & dayBit(cal)) != 0) {
                        e.putString("skip", ymd(cal));
                    }
                } else {
                    e.putInt("h", h).putInt("m", m).putBoolean("on", true).putInt("days",
                            "tous_les_jours".equals(jours) ? EVERY_DAY : "week-end".equals(jours) ? WEEKEND : WEEKDAYS);
                    e.remove("skip");
                }
                break;
            }
            case "skip_next_alarm": {
                long u = nextUsual(c, System.currentTimeMillis());
                long once = p.getLong("once", 0);
                if (once > System.currentTimeMillis() && (u == 0 || once < u)) e.remove("once");
                else if (u > 0) e.putString("skip", ymdOf(u));
                else return "Il n'y a pas de réveil prévu.";
                e.remove("snooze");
                break;
            }
            case "cancel_alarm": {
                String quoi = a.optString("quoi", "tout");
                if (!"habituel".equals(quoi)) e.remove("once").remove("snooze");
                if (!"une_fois".equals(quoi)) e.putBoolean("on", false);
                break;
            }
            default:
                return null;
        }
        e.commit();
        schedule(c);
        return null;
    }

    private static String ymdOf(long t) {
        return new SimpleDateFormat("yyyyMMdd", Locale.ROOT).format(t);
    }
}
