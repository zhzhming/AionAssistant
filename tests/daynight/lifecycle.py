"""Small framework additions for the real LampObserverService + DayNightController."""


def framework(common):
    stubs = common.copy()
    del stubs['com.aion.assistant.daynight.LampObserverService']
    stubs['android.os.Handler'] += 'public boolean post(Runnable task) { return postDelayed(task, 0); }'
    stubs['android.content.Intent'] += '''
        public static final String ACTION_SCREEN_ON="ON", ACTION_SCREEN_OFF="OFF",
            ACTION_PACKAGE_ADDED="ADD", ACTION_PACKAGE_REMOVED="REMOVE", ACTION_PACKAGE_REPLACED="REPLACE";
        public android.net.Uri data;
        public android.net.Uri getData() { return data; }
    '''
    stubs['android.content.Context'] += '''
        public static final String POWER_SERVICE="power";
        public void startForegroundService(Intent i) {}
        public void startService(Intent i) {}
    '''
    stubs['android.provider.Settings'] = stubs['android.provider.Settings'].replace(
        'public static int mode=1;', 'public static int mode=1; public static android.net.Uri getUriFor(String k) {return new android.net.Uri(k);}')
    stubs.update({
        'android.os.Build': '''
            public static class VERSION_CODES { public static final int O=26; }
            public static class VERSION { public static int SDK_INT=27; }
        ''',
        'android.os.IBinder': '',
        'android.os.SystemClock': 'public static long now; public static long elapsedRealtime() {return now;}',
        'android.os.PowerManager': '''
            public boolean fail, interactive=true;
            public boolean isInteractive() { if (fail) throw new SecurityException(); return interactive; }
        ''',
        'android.net.Uri': '''
            final String data;
            public Uri(String s) { data=s; }
            public String getSchemeSpecificPart() { return data; }
        ''',
        'android.content.IntentFilter': 'public void addAction(String a) {} public void addDataScheme(String s) {}',
        'android.database.ContentObserver': '''
            public ContentObserver(android.os.Handler h) {}
            public void onChange(boolean b) {}
            public void onChange(boolean b, android.net.Uri u) {}
        ''',
        'android.content.ContentResolver': '''
            public android.database.ContentObserver observer;
            public void registerContentObserver(android.net.Uri uri, boolean b, android.database.ContentObserver o) {
                assert observer==null; observer=o;
            }
            public void unregisterContentObserver(android.database.ContentObserver o) { assert o==observer; observer=null; }
        ''',
        'android.R': 'public static class drawable { public static int ic_menu_day=1; }',
        'android.app.NotificationChannel': '''
            public NotificationChannel(String id, CharSequence name, int importance) {}
            public void setDescription(String text) {}
        ''',
        'android.app.NotificationManager': '''
            public static final int IMPORTANCE_LOW=2;
            public void createNotificationChannel(NotificationChannel c) {}
        ''',
        'android.app.Notification': '''
            public static final String CATEGORY_SERVICE="service";
            public static class Builder {
                public Builder(android.content.Context c, String... channel) {}
                public Builder setSmallIcon(int icon) {return this;}
                public Builder setContentTitle(String s) {return this;}
                public Builder setContentText(String s) {return this;}
                public Builder setOngoing(boolean b) {return this;}
                public Builder setCategory(String s) {return this;}
                public Notification build() {return new Notification();}
            }
        ''',
        'android.app.Service': '''
            public static final int START_STICKY=1;
            public boolean failSend, failPrefs;
            public int stops, foreground;
            public final android.os.PowerManager power=new android.os.PowerManager();
            public final android.content.ContentResolver resolver=new android.content.ContentResolver();
            public final java.util.List<android.content.BroadcastReceiver> receivers=new java.util.ArrayList<>();
            public void registerReceiver(android.content.BroadcastReceiver r, android.content.IntentFilter f) { receivers.add(r); }
            public void unregisterReceiver(android.content.BroadcastReceiver r) { assert receivers.remove(r); }
            public android.content.ContentResolver getContentResolver() {return resolver;}
            public <T> T getSystemService(Class<T> cls) {return null;}
            public Object getSystemService(String name) {
                if (POWER_SERVICE.equals(name)) return power;
                return new ActivityManager() {
                    public java.util.List<RunningAppProcessInfo> getRunningAppProcesses() {
                        return java.util.Collections.singletonList(new RunningAppProcessInfo());
                    }
                };
            }
            public void sendBroadcast(android.content.Intent i) {
                if (failSend) throw new SecurityException("broadcast rejected");
                super.sendBroadcast(i);
            }
            public android.content.SharedPreferences getSharedPreferences(String name, int mode) {
                if (failPrefs) throw new IllegalStateException("locked");
                return prefs;
            }
            public void onCreate() {}
            public void onDestroy() {}
            public void stopSelf() {stops++;}
            public void startForeground(int id, Notification n) {foreground++;}
            public void stopForeground(boolean remove) {assert remove;foreground--;}
            public int onStartCommand(android.content.Intent i, int flags, int id) {return 0;}
            public void onConfigurationChanged(android.content.res.Configuration c) {}
            public android.os.IBinder onBind(android.content.Intent i) {return null;}
        ''',
    })
    return stubs
