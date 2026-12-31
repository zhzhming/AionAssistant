import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.os.Handler;
import android.provider.Settings;
import android.util.Log;
import com.aion.assistant.backkey.BackKeyService;
import com.aion.assistant.core.AdbController;
import com.aion.assistant.core.BootReceiver;
import com.aion.assistant.daynight.DayNightController;
import com.aion.assistant.daynight.LampBootReceiver;
import com.aion.assistant.daynight.LampObserverService;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.FutureTask;

/** One case per JVM so the process-local once guard is never reset by test code. */
public class BootRetryTest {
    static final Context app = new Context();
    static final List<Long> expected = Arrays.asList(0L, 3000L, 8000L, 15000L, 30000L, 60000L, 120000L);

    static void lamp(String action) {
        new LampBootReceiver().onReceive(app, new Intent(action));
    }

    static void singleBatch() {
        assert Handler.delays.equals(expected) : Handler.delays;
        assert Handler.queue.size() == 7;
    }

    static void fireNext() {
        Handler.delays.remove(0);
        Handler.queue.remove(0).run();
    }

    static void concurrent() throws Exception {
        CyclicBarrier start = new CyclicBarrier(8);
        List<FutureTask<Void>> jobs = new java.util.ArrayList<>();
        for (int i = 0; i < 8; i++) {
            FutureTask<Void> job = new FutureTask<>(() -> {
                start.await();
                DayNightController.scheduleBootRetries(app);
                return null;
            });
            jobs.add(job);
            new Thread(job).start();
        }
        for (FutureTask<Void> job : jobs) job.get();
        singleBatch();
    }

    public static void main(String[] args) throws Exception {
        switch (args[0]) {
            case "core":
                new BootReceiver().onReceive(app, new Intent(Intent.ACTION_USER_UNLOCKED));
                assert LampObserverService.starts == 1;
                DayNightController.setAutoFollowEnabled(app, true);
                new BootReceiver().onReceive(app, new Intent(Intent.ACTION_BOOT_COMPLETED));
                assert AdbController.reads == 4 && BackKeyService.starts == 2;
                assert LampObserverService.starts == 2;
                assert Handler.queue.isEmpty() && app.sent.isEmpty();
                break;
            case "core-disabled":
                DayNightController.setAutoFollowEnabled(app, false);
                new BootReceiver().onReceive(app, new Intent(Intent.ACTION_BOOT_COMPLETED));
                new BootReceiver().onReceive(app, new Intent(Intent.ACTION_USER_UNLOCKED));
                assert LampObserverService.starts == 0;
                assert AdbController.reads == 4 && BackKeyService.starts == 2;
                assert Handler.queue.isEmpty() && app.sent.isEmpty();
                break;
            case "core-start-failure":
                LampObserverService.fail = true;
                new BootReceiver().onReceive(app, new Intent(Intent.ACTION_BOOT_COMPLETED));
                assert LampObserverService.starts == 1;
                assert AdbController.reads == 2 && BackKeyService.starts == 1;
                assert ("AionBoot:day/night startup rejected: action=" + Intent.ACTION_BOOT_COMPLETED)
                        .equals(Log.lastWarning) : Log.lastWarning;
                assert Handler.queue.isEmpty() && app.sent.isEmpty();
                break;
            case "actions":
                new LampBootReceiver().onReceive(app, null);
                lamp(null);
                lamp("OTHER");
                assert LampObserverService.starts == 0;
                for (String action : Arrays.asList(Intent.ACTION_USER_UNLOCKED, Intent.ACTION_USER_PRESENT,
                        Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED, Intent.ACTION_DATE_CHANGED,
                        Intent.ACTION_MY_PACKAGE_REPLACED)) lamp(action);
                assert LampObserverService.starts == 6 && Handler.queue.isEmpty();
                lamp(Intent.ACTION_BOOT_COMPLETED);
                assert LampObserverService.starts == 7;
                singleBatch();
                break;
            case "duplicate":
                // Exercise locked boot defensively; the current manifest only registers normal boot.
                lamp(Intent.ACTION_LOCKED_BOOT_COMPLETED);
                lamp(Intent.ACTION_BOOT_COMPLETED);
                singleBatch();
                fireNext();
                Settings.Secure.mode = 2;
                lamp(Intent.ACTION_BOOT_COMPLETED);
                DayNightController.scheduleBootRetries(app);
                assert Handler.delays.equals(expected.subList(1, 7)) : Handler.delays;
                while (!Handler.queue.isEmpty()) fireNext();
                assert app.sent.size() == 7;
                for (int i = 0; i < app.sent.size(); i++) {
                    Intent out = app.sent.get(i);
                    assert "AUTONAVI_STANDARD_BROADCAST_RECV".equals(out.action);
                    assert "com.autonavi.amapauto".equals(out.pkg) && out.flags == 32;
                    assert out.extras.get("KEY_TYPE") == 10048;
                    assert out.extras.get("EXTRA_DAY_NIGHT_MODE") == (i == 0 ? 1 : 2);
                }
                DayNightController.scheduleBootRetries(app);
                assert Handler.queue.isEmpty();
                break;
            case "wake-recovery":
                lamp(Intent.ACTION_BOOT_COMPLETED);
                singleBatch();
                fireNext(); // 0s: day
                Settings.Secure.mode = -1;
                app.getResources().getConfiguration().uiMode = Configuration.UI_MODE_NIGHT_YES;
                lamp(Intent.ACTION_USER_PRESENT);
                assert LampObserverService.starts == 2;
                assert Handler.delays.equals(expected.subList(1, 7)) : Handler.delays;
                assert DayNightController.SOURCE_UI_MODE.equals(DayNightController.resolveNight(app).source);
                fireNext(); // 3s: missing setting, use night configuration
                Settings.Secure.mode = 1;
                fireNext(); // 8s: recovered setting wins over stale night configuration
                assert app.sent.size() == 3 : app.sent.size();
                assert app.sent.get(0).extras.get("EXTRA_DAY_NIGHT_MODE") == 1;
                assert app.sent.get(1).extras.get("EXTRA_DAY_NIGHT_MODE") == 2;
                assert app.sent.get(2).extras.get("EXTRA_DAY_NIGHT_MODE") == 1;
                break;
            case "concurrent":
                concurrent();
                break;
            case "disabled":
                DayNightController.scheduleBootRetries(null);
                DayNightController.setAutoFollowEnabled(app, false);
                lamp(Intent.ACTION_BOOT_COMPLETED);
                DayNightController.scheduleBootRetries(app);
                assert LampObserverService.starts == 0 && Handler.queue.isEmpty();
                DayNightController.setAutoFollowEnabled(app, true);
                lamp(Intent.ACTION_BOOT_COMPLETED);
                singleBatch();
                fireNext();
                DayNightController.setAutoFollowEnabled(app, false);
                while (!Handler.queue.isEmpty()) fireNext();
                assert app.sent.size() == 1;
                break;
            case "start-failure":
                LampObserverService.fail = true;
                lamp(Intent.ACTION_BOOT_COMPLETED);
                singleBatch();
                break;
            case "reject":
                Handler.rejectAt = 3;
                lamp(Intent.ACTION_BOOT_COMPLETED);
                assert Handler.queue.isEmpty() : Handler.delays;
                Handler.rejectAt = -1;
                lamp(Intent.ACTION_BOOT_COMPLETED);
                singleBatch();
                break;
            default:
                throw new AssertionError(args[0]);
        }
        System.out.println("PASS daynight " + args[0]);
    }
}
