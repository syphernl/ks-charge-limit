// SPDX-License-Identifier: Apache-2.0
package nl.syphernl.kiosk.chargelimit;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import me.jxl.kiosk.plugins.KioskPlugin;
import me.jxl.kiosk.plugins.PluginHost;

/**
 * Once a minute, reads the battery level and flips the kernel's charging
 * switch through Shizuku: off at Stop charging at, on again at Resume charging
 * at. In between it leaves the switch alone, so the level drifts down from the
 * upper limit to the lower one before charging starts again. Writing a sysfs
 * node needs root, so Shizuku must run as uid 0.
 */
public final class ChargeLimitPlugin implements KioskPlugin {
    static final String BATTERY = "/sys/class/power_supply/battery";
    /** Known switches: the file, the value that lets the battery charge and the value that stops it. */
    static final String[][] CONTROLS = {
        {BATTERY + "/device/Charging_Enable", "1", "0"}, // Amazon Fire HD 8 (karnak)
        {BATTERY + "/charging_enable", "1", "0"}, // Lenovo Tab M10 FHD Plus (TB-X606F)
        {BATTERY + "/charging_enabled", "1", "0"},
        {BATTERY + "/battery_charging_enabled", "1", "0"},
        {BATTERY + "/input_suspend", "0", "1"},
        {BATTERY + "/store_mode", "0", "1"},
        // MediaTek K101, Android 8.1. Never read it: on that kernel a read stops charging.
        {"/proc/mtk_battery_cmd/current_cmd", "0 0", "0 1"},
    };
    static final String SH = "/system/bin/sh";
    static final String DETECT = "for f in \"$@\"; do [ -e \"$f\" ] && { echo \"$f\"; exit 0; }; done; exit 1";
    /** Arguments: switch file, value. Lets go of a switch the plugin no longer uses. */
    static final String WRITE = "echo \"$2\" > \"$1\"";
    /**
     * Arguments: battery folder, switch file, on value, off value, mode, stop level, resume level. Mode "charge"
     * turns charging on. "limit" turns it on at or below the resume level and off at or above the stop level.
     * "start" does the same but also stops in between, because some switches cannot be read back and the
     * plugin has to know where it stands. Prints the level, what it did and the kernel's charging status.
     */
    static final String TICK = "cap=$(cat \"$1/capacity\") || exit 3; act=keep; "
        + "if [ \"$5\" = charge ] || [ \"$cap\" -le \"$7\" ]; then echo \"$3\" > \"$2\" || exit 4; act=charging; "
        + "elif [ \"$5\" = start ] || [ \"$cap\" -ge \"$6\" ]; then echo \"$4\" > \"$2\" || exit 4; act=paused; fi; "
        + "echo \"$cap $act $(cat \"$1/status\")\"";
    static final long INTERVAL_SECONDS = 60;
    static final int TIMEOUT_MS = 5000;
    static final String[] STOP_OPTIONS = percents(50, 100);
    static final String[] RESUME_OPTIONS = percents(20, 95);

    private final boolean schedule;
    private PluginHost host;
    private ScheduledExecutorService scheduler;
    private final Map<String, Object> settings = new LinkedHashMap<>();
    private final Set<String> broken = new HashSet<>();
    private boolean enabled;
    private int stopAt;
    private int resumeAt;
    private String[] control;
    /** The switch from the settings, or null to pick one of CONTROLS. */
    private String[] custom;
    /** A switch replaced while it may still hold charging off. Gets "charge" once before anything else runs. */
    private String[] release;
    /** A switch that refused its release, so it may still hold charging off. Every status says so. */
    private String stuck;
    /** Write "charge" once: the limit was turned off, starts off, or Stop charging at went up while paused. */
    private boolean charge;
    private boolean started;
    private boolean busy;
    /** Something changed while a command ran, so run again when it returns. */
    private boolean dirty;
    private int session;
    /** Counts switch changes, so an answer about the old switch is not applied to the new one. */
    private int changes;
    private Boolean paused;
    /** Counts requests for an early tick, so tests can see one without a scheduler. */
    int requested;

    public ChargeLimitPlugin() { this(true); }

    /** Tests drive tick themselves. */
    ChargeLimitPlugin(boolean schedule) { this.schedule = schedule; }

    @Override
    public synchronized void start(PluginHost host, Map<String, Object> settings) {
        this.host = host;
        session++;
        busy = false;
        control = null;
        release = null;
        stuck = null;
        broken.clear();
        started = false;
        paused = null;
        stopAt = 0;
        resumeAt = 0;
        host.publishTextSensor("status", "Status", null);
        host.publishTextSensor("switch", "Charging switch", null);
        host.publishBinarySensor("paused", "Charging paused", "", null);
        configure(settings);
        // A session that starts with the limit off may follow one that left charging stopped.
        charge = !enabled;
        if (!schedule) return;
        scheduler = Executors.newSingleThreadScheduledExecutor();
        scheduler.scheduleWithFixedDelay(this::tick, 2, INTERVAL_SECONDS, TimeUnit.SECONDS);
    }

    @Override
    public synchronized void configure(Map<String, Object> values) {
        settings.clear();
        settings.putAll(values);
        setEnabled(!Boolean.FALSE.equals(values.get("enabled")));
        String[] wanted = custom(values);
        if (!Arrays.equals(wanted, custom)) {
            custom = wanted;
            broken.clear();
            // The old switch may hold charging off, or a command still running on it may stop charging.
            drop(busy || !Boolean.FALSE.equals(paused));
        }
        int stop = level(values.get("stopAt"), 85);
        int resume = level(values.get("resumeAt"), 50);
        setLevels(stop, resume, resume != resumeAt && stop == stopAt);
        if (stop != stopAt || resume != resumeAt) save();
        publishControls();
        soon();
    }

    @Override
    public void execute(String command, Map<String, Object> arguments) {
        throw new IllegalArgumentException("Unknown command: " + command);
    }

    @Override
    public synchronized void onEvent(String event, Map<String, Object> payload) {
        if ("switch.limit".equals(event)) {
            setEnabled(Boolean.TRUE.equals(payload.get("on")));
        } else if ("select.stop_at".equals(event)) {
            setLevels(parse((String) payload.get("option")), resumeAt, false);
        } else if ("select.resume_at".equals(event)) {
            setLevels(stopAt, parse((String) payload.get("option")), true);
        } else if ("shizuku.state".equals(event)) {
            soon();
            return;
        } else {
            return;
        }
        save();
        publishControls();
        soon();
    }

    @Override
    public void stop() {
        ScheduledExecutorService stopping;
        synchronized (this) {
            stopping = scheduler;
            scheduler = null;
        }
        if (stopping != null) {
            stopping.shutdownNow();
            try {
                stopping.awaitTermination(1, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        PluginHost releasing;
        String[] held;
        synchronized (this) {
            // A command still running may stop charging after the write below, so wait for its answer first.
            long end = System.currentTimeMillis() + 1000;
            try {
                for (long left; busy && (left = end - System.currentTimeMillis()) > 0; ) wait(left);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            held = release != null ? release
                : control != null && (busy || !Boolean.FALSE.equals(paused)) ? control : null;
            releasing = host;
            host = null;
            session++;
            busy = false;
        }
        if (held != null && releasing != null) letGo(releasing, held);
    }

    /**
     * Writes "charge" on the way out, waiting within stop()'s three seconds. Kiosk Satellite 2026.11.16 and newer
     * keep Shizuku open during stop(). Older ones revoke it first, the call throws and the switch stays as it is.
     * A second try covers a refusal, thrown or answered, such as in Shizuku's 250 ms gap after a tick that just ran.
     */
    static void letGo(PluginHost host, String[] sw) {
        for (int attempt = 0; attempt < 2; attempt++) {
            CountDownLatch done = new CountDownLatch(1);
            boolean[] wrote = new boolean[1];
            try {
                if (attempt > 0) Thread.sleep(300);
                host.executeShizuku(new String[] {SH, "-c", WRITE, "sh", sw[0], sw[1]}, 1500, (ok, data, error) -> {
                    wrote[0] = ok && exitCode(data) == 0;
                    done.countDown();
                });
                // Without an answer the write may still land, and stop() has no time left for another.
                if (!done.await(1500, TimeUnit.MILLISECONDS) || wrote[0]) return;
            } catch (RuntimeException e) {
                // Refused before it ran: try again.
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /** Stops using the switch. One that may hold charging off gets "charge" once before anything else runs. */
    private void drop(boolean held) {
        if (held && control != null) release = control;
        control = null;
        started = false;
        paused = null;
        changes++;
        if (host == null) return;
        host.publishTextSensor("switch", "Charging switch", null);
        host.publishBinarySensor("paused", "Charging paused", "", null);
    }

    /** Turning the limit off charges once, then leaves the switch to whatever else manages it. */
    private void setEnabled(boolean on) {
        if (enabled && !on) charge = true;
        if (on) charge = false;
        enabled = on;
        dirty = true;
    }

    /** The changed level wins: a higher resume level pushes stop up, a lower stop level pushes resume down. */
    private void setLevels(int stop, int resume, boolean resumeChanged) {
        if (resume >= stop) {
            if (resumeChanged) stop = Math.min(100, resume + 5);
            else resume = stop - 5;
        }
        // Topping up past the old limit should not wait for the battery to drain to the resume level.
        if (enabled && stop > stopAt && Boolean.TRUE.equals(paused)) charge = true;
        stopAt = stop;
        resumeAt = resume;
        dirty = true;
    }

    private void save() {
        settings.put("enabled", enabled);
        settings.put("stopAt", stopAt);
        settings.put("resumeAt", resumeAt);
        if (host != null) host.saveSettings(new LinkedHashMap<>(settings));
    }

    private void publishControls() {
        if (host == null) return;
        host.publishSwitch("limit", "Charge limit", enabled);
        host.publishSelect("stop_at", "Stop charging at", STOP_OPTIONS, stopAt + "%");
        host.publishSelect("resume_at", "Resume charging at", RESUME_OPTIONS, resumeAt + "%");
    }

    private void soon() {
        requested++;
        if (scheduler != null) scheduler.schedule(this::tick, 300, TimeUnit.MILLISECONDS);
    }

    synchronized void tick() {
        if (host == null || busy) return;
        dirty = false;
        if (!enabled && !charge && release == null) {
            report("Off, charges normally", false);
            return;
        }
        String problem = release == null && custom != null ? invalid(custom) : null;
        if (problem != null) {
            report(problem, true);
            return;
        }
        Map<String, Object> state = host.shizukuState();
        if (!"ready".equals(state.get("status"))) {
            report("No Shizuku access for Kiosk Satellite", true);
            return;
        }
        Object uid = state.get("uid");
        if (!(uid instanceof Number) || ((Number) uid).intValue() != 0) {
            report("Shizuku runs without root, so it cannot switch charging", true);
            return;
        }
        final String mode = release != null ? "release" : control == null ? null : charge ? "charge" : started ? "limit" : "start";
        String[] command;
        if (release != null) {
            command = new String[] {SH, "-c", WRITE, "sh", release[0], release[1]};
        } else if (mode == null) {
            List<String> args = new ArrayList<>();
            args.add(SH);
            args.add("-c");
            args.add(DETECT);
            args.add("sh");
            for (String[] candidate : candidates()) if (!broken.contains(candidate[0])) args.add(candidate[0]);
            command = args.toArray(new String[0]);
        } else {
            command = new String[] {SH, "-c", TICK, "sh", BATTERY, control[0], control[1], control[2], mode,
                String.valueOf(stopAt), String.valueOf(resumeAt)};
        }
        busy = true;
        final int current = session;
        final int changed = changes;
        try {
            host.executeShizuku(command, TIMEOUT_MS, (ok, data, error) -> done(current, changed, mode, ok, data, error));
        } catch (RuntimeException e) {
            busy = false;
            report(e.getMessage(), true);
        }
    }

    private synchronized void done(int from, int changed, String mode, boolean ok, Object data, String error) {
        if (from != session || host == null) return;
        busy = false;
        notifyAll();
        try {
            // An answer about a switch configure() replaced, and already queued to let go of.
            if (changed != changes) dirty = true;
            else handle(mode, ok, data, error);
        } finally {
            if (dirty) soon();
        }
    }

    private void handle(String mode, boolean ok, Object data, String error) {
        if ("release".equals(mode)) {
            // One try, as when the limit is turned off, so a switch that hangs cannot hold up the new one.
            if (!ok || exitCode(data) != 0) stuck = release[0];
            release = null;
            soon();
            return;
        }
        if (!ok) {
            report(error, true);
            return;
        }
        Map<?, ?> result = (Map<?, ?>) data;
        int exit = exitCode(data);
        String out = String.valueOf(result.get("stdout")).trim();
        if (mode == null) {
            control = exit == 0 ? find(out) : null;
            if (control == null) {
                report(custom == null ? "This device has no charging switch that works"
                    : "Cannot use " + custom[0] + ": it is missing or refused the write", true);
            } else {
                host.publishTextSensor("switch", "Charging switch", control[0]);
                soon();
            }
            return;
        }
        if (exit == 3) {
            report("Could not read the battery level", true);
            return;
        }
        if (exit == 4) {
            // Some kernels list a switch they cannot write. Try the next one.
            report("Could not write " + control[0], true);
            broken.add(control[0]);
            drop(Boolean.TRUE.equals(paused));
            soon();
            return;
        }
        if (exit != 0) {
            report("Command failed with exit code " + exit + ": " + String.valueOf(result.get("stderr")).trim(), true);
            return;
        }
        Reading reading = Reading.parse(out);
        if (reading == null) {
            report("Unexpected output: " + out, true);
            return;
        }
        if ("charge".equals(mode)) charge = false;
        else started = true;
        if ("paused".equals(reading.action)) paused = true;
        else if ("charging".equals(reading.action)) paused = false;
        host.publishBinarySensor("paused", "Charging paused", "", enabled ? paused : Boolean.FALSE);
        report(describe(reading), false);
    }

    String describe(Reading reading) {
        if (!enabled) return "Off, charges normally (" + reading.level + "%)";
        if (Boolean.TRUE.equals(paused)) return "Paused at " + reading.level + "%, resumes at " + resumeAt + "%";
        return "Charging to " + stopAt + "% (" + reading.level + "%)";
    }

    private void report(String message, boolean error) {
        if (host == null) return;
        if (stuck != null) {
            message += ". Could not let go of " + stuck;
            error = true;
        }
        host.status(message, error);
        host.publishTextSensor("status", "Status", message);
    }

    private String[][] candidates() {
        return custom != null ? new String[][] {custom} : CONTROLS;
    }

    private String[] find(String path) {
        for (String[] candidate : candidates()) if (candidate[0].equals(path)) return candidate;
        return null;
    }

    /** The switch from the settings: null to pick a known one, else the file, the charge value and the stop value. */
    static String[] custom(Map<String, Object> values) {
        String path = text(values.get("switchPath"));
        if (path.isEmpty()) return null;
        return new String[] {path, text(values.get("chargeValue")), text(values.get("stopValue"))};
    }

    /**
     * Why a switch from the settings cannot be used, or null. Root writes it, so it must be a kernel file: under /sys/
     * or /proc/ with plain names, but not in a process folder, whose root, cwd and fd links lead to any file.
     */
    static String invalid(String[] sw) {
        String[] parts = sw[0].split("/", -1);
        boolean kernel = parts.length > 2 && parts[0].isEmpty()
            && (parts[1].equals("sys") || parts[1].equals("proc") && !parts[2].matches("[0-9]+|self|thread-self"));
        for (int i = 1; i < parts.length; i++) kernel &= !parts[i].matches("\\.{0,2}");
        if (!kernel) return "The charging switch must be a file under /sys/ or /proc/, outside /proc/self/ and /proc/<pid>/";
        if (sw[1].isEmpty() || sw[2].isEmpty()) return "Set both values of the charging switch";
        if (sw[1].equals(sw[2])) return "The two values of the charging switch must differ";
        return null;
    }

    static int exitCode(Object data) {
        return ((Number) ((Map<?, ?>) data).get("exitCode")).intValue();
    }

    static String text(Object value) {
        return value instanceof String ? ((String) value).trim() : "";
    }

    static int level(Object value, int fallback) {
        return value instanceof Number ? ((Number) value).intValue() : fallback;
    }

    static int parse(String option) {
        return Integer.parseInt(option.replace("%", "").trim());
    }

    static String[] percents(int from, int to) {
        String[] options = new String[(to - from) / 5 + 1];
        for (int i = 0; i < options.length; i++) options[i] = (from + i * 5) + "%";
        return options;
    }

    static final class Reading {
        final int level;
        final String action;
        final String status;

        Reading(int level, String action, String status) {
            this.level = level;
            this.action = action;
            this.status = status;
        }

        /** "85 paused Discharging". The status can hold spaces, such as "Cmd discharging" on a Fire. */
        static Reading parse(String out) {
            String[] parts = out.split(" ", 3);
            if (parts.length < 2) return null;
            try {
                return new Reading(Integer.parseInt(parts[0]), parts[1], parts.length > 2 ? parts[2] : "");
            } catch (NumberFormatException e) {
                return null;
            }
        }
    }
}
