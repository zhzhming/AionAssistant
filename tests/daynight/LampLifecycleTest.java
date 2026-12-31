import android.content.BroadcastReceiver;
import android.content.Intent;
import android.content.res.Configuration;
import android.database.ContentObserver;
import android.net.Uri;
import android.os.Handler;
import android.os.SystemClock;
import android.provider.Settings;
import com.aion.assistant.daynight.DayNightController;
import com.aion.assistant.daynight.LampObserverService;

/** Virtual time. Deliver callbacks captured before unregister, including after destruction. */
public final class LampLifecycleTest {
    private static void fire(long delay) {
        int index = Handler.delays.indexOf(delay);
        assert index >= 0 : Handler.delays;
        Handler.delays.remove(index);
        SystemClock.now += delay;
        Handler.queue.remove(index).run();
    }

    private static void only(long delay) {
        assert Handler.queue.size() == 1 && Handler.delays.get(0) == delay : Handler.delays;
    }

    private static void start(LampObserverService s) {
        s.onCreate();
        assert s.foreground == 1 && s.receivers.size() == 2 && s.resolver.observer != null;
        for (int i = 1; i <= 5; i++) {
            int result = s.onStartCommand(null, 0, i);
            assert result == s.START_STICKY;
        }
        only(0);
    }

    private static void destroy(LampObserverService s) {
        s.onDestroy();
        assert s.receivers.isEmpty() && s.resolver.observer == null && s.foreground == 0;
        assert Handler.queue.isEmpty() : Handler.delays;
    }

    public static void main(String[] args) {
        LampObserverService s = new LampObserverService();
        start(s);
        ContentObserver observer = s.resolver.observer;
        BroadcastReceiver screen = s.receivers.get(0);
        BroadcastReceiver packages = s.receivers.get(1);
        Intent update = new Intent(Intent.ACTION_PACKAGE_REPLACED);
        update.data = new Uri("com.autonavi.amapauto");
        fire(0);
        only(15000);
        assert s.sent.size() == 1;
        switch (args[0]) {
            case "late":
                Runnable stale = Handler.queue.get(0);
                destroy(s);
                Settings.Secure.mode = 2;
                observer.onChange(false);
                screen.onReceive(s, new Intent(Intent.ACTION_USER_PRESENT));
                packages.onReceive(s, update);
                s.onConfigurationChanged(new Configuration());
                stale.run();
                assert s.sent.size() == 1 && Handler.queue.isEmpty() : Handler.delays;
                break;
            case "send":
                Settings.Secure.mode = 2;
                s.failSend = true;
                for (int i = 0; i < 3; i++) {
                    observer.onChange(false);
                    fire(0);
                    assert s.sent.size() == 1;
                    only(15000);
                }
                s.failSend = false;
                observer.onChange(false);
                fire(0); // no clock progress; failed attempt must not suppress retry
                assert s.sent.size() == 2;
                assert s.sent.get(1).extras.get("EXTRA_DAY_NIGHT_MODE") == 2;
                only(15000);
                destroy(s);
                break;
            case "power":
                s.power.fail = true;
                fire(15000);
                only(15000);
                assert s.sent.size() == 2;
                s.power.fail = false;
                fire(15000);
                only(15000);
                assert s.sent.size() == 3;
                destroy(s);
                break;
            case "prefs":
                s.failPrefs = true;
                fire(15000);
                only(15000);
                assert s.sent.size() == 2 && s.stops == 0;
                s.failPrefs = false;
                fire(15000);
                assert s.sent.size() == 3;
                destroy(s);
                break;
            case "wake":
                s.power.interactive = false;
                screen.onReceive(s, new Intent(Intent.ACTION_SCREEN_OFF));
                fire(0);
                only(30000);
                assert s.sent.size() == 1;
                s.power.interactive = true;
                screen.onReceive(s, new Intent(Intent.ACTION_SCREEN_ON));
                packages.onReceive(s, update);
                observer.onChange(false);
                s.onConfigurationChanged(new Configuration());
                fire(0);
                only(15000);
                assert s.sent.size() == 2;
                packages.onReceive(s, update);
                fire(0);
                assert s.sent.size() == 3;
                destroy(s);
                break;
            case "restart":
                destroy(s);
                LampObserverService next = new LampObserverService();
                start(next);
                fire(0);
                observer.onChange(false);
                only(15000);
                assert next.sent.size() == 1;
                destroy(next);
                break;
            case "disabled":
                DayNightController.setAutoFollowEnabled(s, false);
                assert s.stopRequests == 1;
                fire(15000);
                assert s.stops == 1 && Handler.queue.isEmpty();
                screen.onReceive(s, new Intent(Intent.ACTION_SCREEN_ON));
                observer.onChange(false);
                assert Handler.queue.isEmpty() && s.sent.size() == 1;
                destroy(s);
                break;
            default: throw new AssertionError(args[0]);
        }
        System.out.println("PASS lifecycle " + args[0]);
    }
}
