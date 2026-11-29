// SPDX-License-Identifier: Apache-2.0
package nl.syphernl.kiosk.chargelimit;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import me.jxl.kiosk.plugins.PluginHost;

public final class ChargeLimitPluginTest {
    static final class Host implements PluginHost {
        final Map<String, Object> shizuku = new HashMap<>();
        final List<String[]> commands = new ArrayList<>();
        final Map<String, Object> selects = new HashMap<>();
        final Map<String, Boolean> switches = new HashMap<>();
        final Map<String, Boolean> binaries = new HashMap<>();
        Map<String, Object> saved;
        final Map<String, String> texts = new HashMap<>();
        /** Answer at once with exit 0, as Kiosk Satellite does for the write in stop(). */
        boolean instant;
        /** Refuse this many commands through the callback, as Kiosk Satellite does when busy. */
        int refusals;
        PluginHost.CommandCallback pending;
        String status;
        boolean statusError;

        Host() {
            shizuku.put("status", "ready");
            shizuku.put("uid", 0);
        }
        public Map<String, Object> shizukuState() { return new HashMap<>(shizuku); }
        public void executeShizuku(String[] command, int timeoutMs, PluginHost.CommandCallback callback) {
            commands.add(command);
            pending = callback;
            if (refusals > 0) {
                refusals--;
                fail("busy");
            } else if (instant) {
                answer(0, "");
            }
        }
        public void publishSwitch(String key, String name, boolean state) { switches.put(key, state); }
        public void publishSelect(String key, String name, String[] options, String state) { selects.put(key, state); }
        public void publishTextSensor(String key, String name, String state) { texts.put(key, state); }
        public void publishBinarySensor(String key, String name, String deviceClass, Boolean state) { binaries.put(key, state); }
        public void saveSettings(Map<String, Object> values) { saved = values; }
        public void status(String message, boolean error) { status = message; statusError = error; }
        public void showWindow(String title, String message, String buttonLabel) {}
        public void hideWindow() {}
        public void log(String message) {}

        void answer(int exitCode, String stdout) {
            Map<String, Object> result = new HashMap<>();
            result.put("exitCode", exitCode);
            result.put("stdout", stdout);
            result.put("stderr", "");
            PluginHost.CommandCallback callback = pending;
            pending = null;
            callback.onResult(true, result, null);
        }
        void fail(String error) {
            PluginHost.CommandCallback callback = pending;
            pending = null;
            callback.onResult(false, null, error);
        }
        String[] last() { return commands.get(commands.size() - 1); }
        String mode() { return last()[8]; }
    }

    static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    static Map<String, Object> settings(boolean enabled, int stop, int resume) {
        Map<String, Object> settings = new LinkedHashMap<>();
        settings.put("enabled", enabled);
        settings.put("stopAt", stop);
        settings.put("resumeAt", resume);
        return settings;
    }

    /** Started, with the Lenovo switch detected and the first tick answered at the given level. */
    static ChargeLimitPlugin started(Host host, Map<String, Object> settings, String firstAnswer) {
        ChargeLimitPlugin plugin = new ChargeLimitPlugin(false);
        plugin.start(host, settings);
        plugin.tick();
        host.answer(0, ChargeLimitPlugin.BATTERY + "/charging_enable\n");
        plugin.tick();
        host.answer(0, firstAnswer);
        return plugin;
    }

    public static void main(String[] args) throws Exception {
        tickScriptStopsAndResumes();
        detectScriptPicksTheFirstFile();
        firstTickPausesInBetween();
        pausesAtTheLimit();
        selectsKeepResumeBelowStop();
        settingsPageRaisesStopAndSaves();
        raisingStopWhilePausedChargesAgain();
        switchingOffReleasesOnce();
        startingOffReleasesOnce();
        changeDuringATickRunsAgain();
        unwritableSwitchTriesTheNext();
        staleCallbackIsIgnored();
        refusesShizukuWithoutRoot();
        tickScriptWritesValuesWithSpaces();
        mediatekSwitchIsKnown();
        customSwitchIsUsedAlone();
        invalidCustomSwitchWritesNothing();
        changingTheSwitchLetsGoOfTheOldOne();
        stopLetsGoOfAPausedSwitch();
        switchChangeDuringATickWaitsForIt();
        staleDetectionIsIgnored();
        stopWaitsForARunningTick();
        unwritablePausedSwitchIsLetGo();
        failedReleaseIsNotRetried();
        System.out.println("ChargeLimitPluginTest passed");
    }

    /** Runs the real TICK script against a fake battery folder. */
    static String tick(File dir, int level, String mode) throws Exception {
        return tick(dir, level, mode, "1", "0");
    }

    static String tick(File dir, int level, String mode, String on, String off) throws Exception {
        Files.write(new File(dir, "capacity").toPath(), (level + "\n").getBytes(StandardCharsets.UTF_8));
        Files.write(new File(dir, "status").toPath(), "Cmd discharging\n".getBytes(StandardCharsets.UTF_8));
        Process process = new ProcessBuilder("/bin/sh", "-c", ChargeLimitPlugin.TICK, "sh", dir.getPath(),
            new File(dir, "switch").getPath(), on, off, mode, "85", "50").start();
        String out = new String(readAll(process.getInputStream()), StandardCharsets.UTF_8).trim();
        check(process.waitFor() == 0, "tick script failed: " + out);
        return out;
    }

    static String switchValue(File dir) throws Exception {
        File file = new File(dir, "switch");
        return file.exists() ? new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8).trim() : "";
    }

    static byte[] readAll(java.io.InputStream in) throws Exception {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        for (int n; (n = in.read(buffer)) > 0; ) out.write(buffer, 0, n);
        return out.toByteArray();
    }

    static void tickScriptStopsAndResumes() throws Exception {
        File dir = Files.createTempDirectory("battery").toFile();
        check(tick(dir, 70, "limit").equals("70 keep Cmd discharging"), "limit keeps in between");
        check(switchValue(dir).isEmpty(), "limit wrote in between");
        check(tick(dir, 85, "limit").equals("85 paused Cmd discharging"), "limit pauses at stop");
        check(switchValue(dir).equals("0"), "pause wrote " + switchValue(dir));
        check(tick(dir, 50, "limit").equals("50 charging Cmd discharging"), "limit charges at resume");
        check(switchValue(dir).equals("1"), "charge wrote " + switchValue(dir));
        check(tick(dir, 70, "start").equals("70 paused Cmd discharging"), "start pauses in between");
        check(switchValue(dir).equals("0"), "start wrote " + switchValue(dir));
        check(tick(dir, 40, "start").equals("40 charging Cmd discharging"), "start charges below resume");
        tick(dir, 90, "limit");
        check(tick(dir, 90, "charge").equals("90 charging Cmd discharging"), "charge always charges");
        check(switchValue(dir).equals("1"), "charge mode wrote " + switchValue(dir));
    }

    static void detectScriptPicksTheFirstFile() throws Exception {
        File dir = Files.createTempDirectory("sysfs").toFile();
        File second = new File(dir, "b");
        check(second.createNewFile(), "could not create " + second);
        Process process = new ProcessBuilder("/bin/sh", "-c", ChargeLimitPlugin.DETECT, "sh",
            new File(dir, "a").getPath(), second.getPath()).start();
        String out = new String(readAll(process.getInputStream()), StandardCharsets.UTF_8).trim();
        check(process.waitFor() == 0, "detect failed");
        check(out.equals(second.getPath()), "detect picked " + out);
    }

    static void firstTickPausesInBetween() {
        Host host = new Host();
        started(host, settings(true, 85, 50), "70 paused Discharging\n");
        check(host.mode().equals("start"), "first tick mode " + host.mode());
        check(Boolean.TRUE.equals(host.binaries.get("paused")), "paused unknown after the first tick");
    }

    static void pausesAtTheLimit() {
        Host host = new Host();
        ChargeLimitPlugin plugin = started(host, settings(true, 85, 50), "60 paused Discharging\n");
        plugin.tick();
        String[] command = host.last();
        check(command[5].equals(ChargeLimitPlugin.BATTERY + "/charging_enable"), "switch " + command[5]);
        check(host.mode().equals("limit") && command[9].equals("85") && command[10].equals("50"), "limit arguments");
        host.answer(0, "90 paused Discharging\n");
        check(Boolean.TRUE.equals(host.binaries.get("paused")), "not paused");
        check(host.status.equals("Paused at 90%, resumes at 50%"), host.status);
        check(!host.statusError, "error status");
        plugin.tick();
        host.answer(0, "70 keep Discharging\n");
        check(Boolean.TRUE.equals(host.binaries.get("paused")), "keep lost the pause");
    }

    static void selectsKeepResumeBelowStop() throws Exception {
        Host host = new Host();
        ChargeLimitPlugin plugin = started(host, settings(true, 80, 50), "60 charging Charging\n");
        plugin.onEvent("select.resume_at", Collections.singletonMap("option", "80%"));
        check("85%".equals(host.selects.get("stop_at")), "stop " + host.selects.get("stop_at"));
        check("80%".equals(host.selects.get("resume_at")), "resume " + host.selects.get("resume_at"));
        check(Integer.valueOf(85).equals(host.saved.get("stopAt")), "saved stop " + host.saved.get("stopAt"));
        plugin.onEvent("select.stop_at", Collections.singletonMap("option", "60%"));
        check("55%".equals(host.selects.get("resume_at")), "resume " + host.selects.get("resume_at"));
        check(Integer.valueOf(55).equals(host.saved.get("resumeAt")), "saved resume " + host.saved.get("resumeAt"));
    }

    static void settingsPageRaisesStopAndSaves() {
        Host host = new Host();
        ChargeLimitPlugin plugin = started(host, settings(true, 85, 50), "60 charging Charging\n");
        plugin.configure(settings(true, 85, 90));
        check("95%".equals(host.selects.get("stop_at")), "stop " + host.selects.get("stop_at"));
        check("90%".equals(host.selects.get("resume_at")), "resume " + host.selects.get("resume_at"));
        check(Integer.valueOf(95).equals(host.saved.get("stopAt")), "clamped stop not saved");
    }

    static void raisingStopWhilePausedChargesAgain() throws Exception {
        Host host = new Host();
        ChargeLimitPlugin plugin = started(host, settings(true, 85, 50), "85 paused Discharging\n");
        plugin.onEvent("select.stop_at", Collections.singletonMap("option", "100%"));
        plugin.tick();
        check(host.mode().equals("charge"), "raise did not charge: " + host.mode());
        host.answer(0, "85 charging Charging\n");
        check(host.status.equals("Charging to 100% (85%)"), host.status);
        plugin.tick();
        check(host.mode().equals("limit"), "charge repeated");
    }

    static void switchingOffReleasesOnce() throws Exception {
        Host host = new Host();
        ChargeLimitPlugin plugin = started(host, settings(true, 85, 50), "90 paused Discharging\n");
        plugin.onEvent("switch.limit", Collections.singletonMap("on", false));
        check(Boolean.FALSE.equals(host.switches.get("limit")), "switch still on");
        check(Boolean.FALSE.equals(host.saved.get("enabled")), "off not saved");
        plugin.tick();
        check(host.mode().equals("charge"), "no release: " + host.mode());
        host.answer(0, "90 charging Charging\n");
        check(host.status.startsWith("Off"), host.status);
        check(Boolean.FALSE.equals(host.binaries.get("paused")), "still paused");
        int count = host.commands.size();
        plugin.tick();
        check(host.commands.size() == count, "wrote again while off");
    }

    static void startingOffReleasesOnce() {
        Host host = new Host();
        ChargeLimitPlugin plugin = new ChargeLimitPlugin(false);
        plugin.start(host, settings(false, 85, 50));
        plugin.tick();
        host.answer(0, ChargeLimitPlugin.BATTERY + "/charging_enable\n");
        plugin.tick();
        check(host.mode().equals("charge"), "start while off did not release: " + host.mode());
        host.answer(0, "70 charging Charging\n");
        int count = host.commands.size();
        plugin.tick();
        check(host.commands.size() == count, "wrote again while off");
    }

    static void changeDuringATickRunsAgain() throws Exception {
        Host host = new Host();
        ChargeLimitPlugin plugin = started(host, settings(true, 85, 50), "70 paused Discharging\n");
        plugin.tick();
        plugin.onEvent("switch.limit", Collections.singletonMap("on", false));
        plugin.tick();
        check(host.pending != null && host.mode().equals("limit"), "busy tick ran another command");
        int before = plugin.requested;
        host.answer(0, "70 keep Discharging\n");
        check(plugin.requested > before, "no rerun after the busy tick");
        plugin.tick();
        check(host.mode().equals("charge"), "release waited for the next minute: " + host.mode());
    }

    static void unwritableSwitchTriesTheNext() {
        Host host = new Host();
        ChargeLimitPlugin plugin = new ChargeLimitPlugin(false);
        plugin.start(host, settings(true, 85, 50));
        plugin.tick();
        host.answer(0, ChargeLimitPlugin.BATTERY + "/charging_enabled\n");
        plugin.tick();
        host.answer(4, "");
        check(host.statusError, "write failure not reported");
        plugin.tick();
        check(!Arrays.asList(host.last()).contains(ChargeLimitPlugin.BATTERY + "/charging_enabled"), "broken switch tried again");
    }

    static void staleCallbackIsIgnored() {
        Host host = new Host();
        ChargeLimitPlugin plugin = new ChargeLimitPlugin(false);
        plugin.start(host, settings(true, 85, 50));
        plugin.tick();
        PluginHost.CommandCallback old = host.pending;
        plugin.stop();
        plugin.start(host, settings(true, 85, 50));
        Map<String, Object> result = new HashMap<>();
        result.put("exitCode", 0);
        result.put("stdout", ChargeLimitPlugin.BATTERY + "/charging_enable\n");
        old.onResult(true, result, null);
        plugin.tick();
        check(host.last()[2].equals(ChargeLimitPlugin.DETECT), "stale detection was applied");
    }

    static void refusesShizukuWithoutRoot() {
        Host host = new Host();
        host.shizuku.put("uid", 2000);
        ChargeLimitPlugin plugin = new ChargeLimitPlugin(false);
        plugin.start(host, settings(true, 85, 50));
        plugin.tick();
        check(host.commands.isEmpty(), "ran without root");
        check(host.statusError, "no error status");
        plugin.stop();
    }

    static final String MTK = "/proc/mtk_battery_cmd/current_cmd";

    static Map<String, Object> custom(String path, String on, String off) {
        Map<String, Object> settings = settings(true, 85, 50);
        settings.put("switchPath", path);
        settings.put("chargeValue", on);
        settings.put("stopValue", off);
        return settings;
    }

    static void tickScriptWritesValuesWithSpaces() throws Exception {
        File dir = Files.createTempDirectory("mtk").toFile();
        check(tick(dir, 90, "limit", "0 0", "0 1").equals("90 paused Cmd discharging"), "mtk pause");
        check(switchValue(dir).equals("0 1"), "mtk pause wrote " + switchValue(dir));
        tick(dir, 40, "limit", "0 0", "0 1");
        check(switchValue(dir).equals("0 0"), "mtk charge wrote " + switchValue(dir));
    }

    static void mediatekSwitchIsKnown() {
        Host host = new Host();
        ChargeLimitPlugin plugin = new ChargeLimitPlugin(false);
        plugin.start(host, settings(true, 85, 50));
        plugin.tick();
        check(Arrays.asList(host.last()).contains(MTK), "mtk switch not probed");
        host.answer(0, MTK + "\n");
        check(MTK.equals(host.texts.get("switch")), "switch reading " + host.texts.get("switch"));
        plugin.tick();
        String[] command = host.last();
        check(command[5].equals(MTK) && command[6].equals("0 0") && command[7].equals("0 1"), "mtk values");
    }

    static void customSwitchIsUsedAlone() {
        Host host = new Host();
        ChargeLimitPlugin plugin = new ChargeLimitPlugin(false);
        plugin.start(host, custom(" /sys/class/power_supply/x/charge_off ", "0", "1"));
        plugin.tick();
        check(host.last().length == 5 && host.last()[4].equals("/sys/class/power_supply/x/charge_off"), "custom probe "
            + Arrays.toString(host.last()));
        host.answer(0, "/sys/class/power_supply/x/charge_off\n");
        plugin.tick();
        check(host.last()[6].equals("0") && host.last()[7].equals("1"), "custom values");
        host.answer(4, "");
        plugin.tick();
        host.answer(1, "");
        check(host.statusError && host.status.startsWith("Cannot use"), "custom write failure " + host.status);
    }

    static void invalidCustomSwitchWritesNothing() {
        for (Map<String, Object> settings : Arrays.asList(custom("/data/x", "1", "0"), custom("/sys/../data/x", "1", "0"),
                custom("/sys/x", "", "0"), custom("/sys/x", "1", "1"),
                custom("/proc/self/root/data/x", "1", "0"), custom("/proc/1/root/system/build.prop", "1", "0"),
                custom("/proc//1/root/x", "1", "0"), custom("/sys/./x", "1", "0"), custom("/sys/", "1", "0"))) {
            Host host = new Host();
            ChargeLimitPlugin plugin = new ChargeLimitPlugin(false);
            plugin.start(host, settings);
            plugin.tick();
            check(host.commands.isEmpty() && host.statusError, "invalid switch ran: " + settings);
        }
        check(ChargeLimitPlugin.invalid(new String[] {MTK, "0 0", "0 1"}) == null, "mtk path refused");
    }

    static void changingTheSwitchLetsGoOfTheOldOne() {
        Host host = new Host();
        ChargeLimitPlugin plugin = started(host, settings(true, 85, 50), "90 paused Discharging\n");
        plugin.configure(custom(MTK, "0 0", "0 1"));
        check(host.texts.get("switch") == null, "old switch still shown");
        plugin.tick();
        check(Arrays.equals(host.last(), new String[] {ChargeLimitPlugin.SH, "-c", ChargeLimitPlugin.WRITE, "sh",
            ChargeLimitPlugin.BATTERY + "/charging_enable", "1"}), "old switch kept: " + Arrays.toString(host.last()));
        host.answer(0, "");
        plugin.tick();
        check(host.last()[2].equals(ChargeLimitPlugin.DETECT) && host.last()[4].equals(MTK), "new switch not probed");
        host.answer(0, MTK + "\n");
        plugin.tick();
        check(host.mode().equals("start"), "new switch did not start over: " + host.mode());
    }

    static void stopLetsGoOfAPausedSwitch() {
        Host host = new Host();
        ChargeLimitPlugin plugin = started(host, settings(true, 85, 50), "90 paused Discharging\n");
        host.instant = true;
        host.refusals = 1;
        int before = host.commands.size();
        plugin.stop();
        check(host.commands.size() == before + 2 && Arrays.equals(host.last(), write(ENABLE, "1")), "stop kept charging off");
        Host charging = new Host();
        plugin = started(charging, settings(true, 85, 50), "60 charging Charging\n");
        int count = charging.commands.size();
        plugin.stop();
        check(charging.commands.size() == count, "stop wrote while charging");
    }

    static final String ENABLE = ChargeLimitPlugin.BATTERY + "/charging_enable";

    static String[] write(String path, String value) {
        return new String[] {ChargeLimitPlugin.SH, "-c", ChargeLimitPlugin.WRITE, "sh", path, value};
    }

    static void switchChangeDuringATickWaitsForIt() {
        for (int exit : new int[] {0, 4}) {
            Host host = new Host();
            ChargeLimitPlugin plugin = started(host, settings(true, 85, 50), "60 charging Charging\n");
            plugin.tick();
            plugin.configure(custom(MTK, "0 0", "0 1"));
            check(host.binaries.get("paused") == null, "old pause still shown");
            plugin.tick();
            check(host.mode().equals("limit"), "ran during the tick");
            host.answer(exit, "85 paused Discharging\n");
            check(host.binaries.get("paused") == null, "old switch's answer applied");
            plugin.tick();
            check(Arrays.equals(host.last(), write(ENABLE, "1")), "old switch not let go: " + Arrays.toString(host.last()));
            host.answer(0, "");
            plugin.tick();
            check(host.last()[2].equals(ChargeLimitPlugin.DETECT) && host.last()[4].equals(MTK), "new switch not probed");
        }
    }

    static void staleDetectionIsIgnored() {
        Host host = new Host();
        ChargeLimitPlugin plugin = new ChargeLimitPlugin(false);
        plugin.start(host, settings(true, 85, 50));
        plugin.tick();
        plugin.configure(custom(MTK, "0 0", "0 1"));
        host.answer(0, ENABLE + "\n");
        check(!host.statusError, "old detection reported " + host.status);
        plugin.tick();
        check(host.last().length == 5 && host.last()[4].equals(MTK), "new switch not probed: " + Arrays.toString(host.last()));
    }

    static void stopWaitsForARunningTick() throws Exception {
        Host first = new Host();
        ChargeLimitPlugin plugin = started(first, settings(true, 85, 50), "60 charging Charging\n");
        plugin.tick();
        int count = first.commands.size();
        Thread answer = new Thread(() -> {
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                return;
            }
            first.answer(0, "70 keep Charging\n");
        });
        answer.start();
        plugin.stop();
        answer.join();
        check(first.commands.size() == count, "stop wrote although the running tick kept charging on");
        // Without an answer the running tick may still stop charging.
        Host second = new Host();
        plugin = started(second, settings(true, 85, 50), "60 charging Charging\n");
        plugin.tick();
        second.instant = true;
        plugin.stop();
        check(Arrays.equals(second.last(), write(ENABLE, "1")), "stop left the running tick's switch");
    }

    static void unwritablePausedSwitchIsLetGo() {
        Host host = new Host();
        ChargeLimitPlugin plugin = started(host, settings(true, 85, 50), "90 paused Discharging\n");
        plugin.tick();
        host.answer(4, "");
        check(host.texts.get("switch") == null && host.binaries.get("paused") == null, "broken switch still shown");
        plugin.tick();
        check(Arrays.equals(host.last(), write(ENABLE, "1")), "paused switch not let go");
        host.answer(1, "");
        plugin.tick();
        check(host.last()[2].equals(ChargeLimitPlugin.DETECT), "no new detection");
        host.answer(0, ChargeLimitPlugin.BATTERY + "/input_suspend\n");
        plugin.tick();
        check(host.mode().equals("start"), "next switch kept the old state: " + host.mode());
        host.answer(0, "70 paused Discharging\n");
        check(host.statusError && host.status.endsWith("Could not let go of " + ENABLE), host.status);
    }

    static void failedReleaseIsNotRetried() {
        Host host = new Host();
        ChargeLimitPlugin plugin = started(host, settings(true, 85, 50), "90 paused Discharging\n");
        plugin.configure(custom(MTK, "0 0", "0 1"));
        plugin.tick();
        host.fail("timeout");
        plugin.tick();
        check(host.last()[2].equals(ChargeLimitPlugin.DETECT), "release held up the new switch");
    }
}
