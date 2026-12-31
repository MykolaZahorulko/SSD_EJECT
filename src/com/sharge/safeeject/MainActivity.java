package com.sharge.safeeject;

import android.Manifest;
import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {

    private static final String ACTION_USB_PERMISSION = "com.sharge.safeeject.USB_PERMISSION";
    private static final String ACTION_NOTIF_STOP = "com.sharge.safeeject.NOTIF_STOP";
    private static final String NOTIF_CHANNEL_ID = "ssd_eject_status";
    private static final int NOTIF_ID = 1001;
    private static final int REQ_POST_NOTIF = 101;

    // Held across activity pauses/config changes so Android kernel cannot wake/remount SSD before unplug
    private static volatile ScsiSafeStop.HeldLock activeLock = null;
    private static BroadcastReceiver detachCleanupReceiver = null;

    private UsbManager usbManager;
    private StorageManager storageManager;
    private NotificationManager notificationManager;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final StringBuilder logBuffer = new StringBuilder();
    private final SimpleDateFormat timeFmt = new SimpleDateFormat("HH:mm:ss", Locale.US);

    private TextView statusTitleView;
    private TextView statusDetailsView;
    private LinearLayout statusCard;
    private Button primaryButton;
    private Button secondaryButton;
    private TextView logToggleView;
    private LinearLayout logContainer;
    private TextView logView;
    private ScrollView logScrollView;

    private boolean logExpanded = false;
    private boolean isWorking = false;
    private boolean pendingStopAfterPermission = false;
    private boolean wasRemovableMounted = false;
    private boolean autoStoppedForCurrentSession = false;
    private String lastDeviceKey = null;
    private String lastNotifState = "";

    private final Runnable pollRunnable = new Runnable() {
        @Override
        public void run() {
            refreshState();
            handler.postDelayed(this, 600);
        }
    };

    private final BroadcastReceiver usbReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String action = intent.getAction();
            if (ACTION_USB_PERMISSION.equals(action)) {
                UsbDevice device = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                if (device == null) {
                    device = ScsiSafeStop.findTargetMassStorageDevice(usbManager);
                }
                boolean granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                        || (device != null && usbManager.hasPermission(device));
                appendLog("USB-дозвіл: " + (granted ? "НАДАНО" : "ВІДХИЛЕНО"));
                if (granted && pendingStopAfterPermission && device != null) {
                    pendingStopAfterPermission = false;
                    runSafeStop(device);
                } else {
                    pendingStopAfterPermission = false;
                    refreshState();
                }
            } else if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(action)) {
                autoStoppedForCurrentSession = false;
                appendLog("USB-пристрій підключено.");
                refreshState();
            } else if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(action)) {
                releaseActiveLock("кабель відключено");
                autoStoppedForCurrentSession = false;
                wasRemovableMounted = false;
                lastDeviceKey = null;
                cancelNotification();
                appendLog("USB-пристрій відключено.");
                refreshState();
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        usbManager = (UsbManager) getSystemService(Context.USB_SERVICE);
        storageManager = (StorageManager) getSystemService(Context.STORAGE_SERVICE);
        notificationManager = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);

        createNotificationChannel();
        requestNotificationPermissionIfNeeded();
        buildUi();
        appendLog("SSD Eject готовий.");
        handleLaunchIntent(getIntent());
        refreshState();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleLaunchIntent(intent);
    }

    private void handleLaunchIntent(Intent intent) {
        if (intent != null && ACTION_NOTIF_STOP.equals(intent.getAction())) {
            UsbDevice dev = ScsiSafeStop.findTargetMassStorageDevice(usbManager);
            if (dev != null && activeLock == null && !isWorking) {
                requestPermissionAndStop(dev);
            }
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        IntentFilter filter = new IntentFilter();
        filter.addAction(ACTION_USB_PERMISSION);
        filter.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);
        filter.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(usbReceiver, filter, Context.RECEIVER_EXPORTED);
        } else {
            registerReceiver(usbReceiver, filter);
        }
        handler.removeCallbacks(pollRunnable);
        handler.post(pollRunnable);
    }

    @Override
    protected void onPause() {
        super.onPause();
        handler.removeCallbacks(pollRunnable);
        try {
            unregisterReceiver(usbReceiver);
        } catch (Exception ignored) {
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        executor.shutdownNow();
    }

    private void buildUi() {
        ScrollView rootScroll = new ScrollView(this);
        rootScroll.setFillViewport(true);
        rootScroll.setBackgroundColor(Color.parseColor("#0D0E11"));

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(22), dp(52), dp(22), dp(28));
        rootScroll.addView(root);

        // Minimalist Header
        TextView title = new TextView(this);
        title.setText("SSD Eject");
        title.setTextColor(Color.parseColor("#FFD400"));
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 28);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title);

        TextView subtitle = new TextView(this);
        subtitle.setText("SHARGE Disk Pro 2 • NVMe Safe Stop");
        subtitle.setTextColor(Color.parseColor("#71717A"));
        subtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        subtitle.setPadding(0, dp(2), 0, dp(24));
        root.addView(subtitle);

        // Status card
        statusCard = new LinearLayout(this);
        statusCard.setOrientation(LinearLayout.VERTICAL);
        statusCard.setPadding(dp(18), dp(16), dp(18), dp(16));
        statusCard.setBackground(makeCardDrawable("#16181D", "#27272A"));
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cardLp.bottomMargin = dp(18);
        root.addView(statusCard, cardLp);

        statusTitleView = new TextView(this);
        statusTitleView.setTextColor(Color.WHITE);
        statusTitleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        statusTitleView.setTypeface(Typeface.DEFAULT_BOLD);
        statusCard.addView(statusTitleView);

        statusDetailsView = new TextView(this);
        statusDetailsView.setTextColor(Color.parseColor("#A1A1AA"));
        statusDetailsView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        statusDetailsView.setPadding(0, dp(8), 0, 0);
        statusCard.addView(statusDetailsView);

        // Primary action button
        primaryButton = new Button(this);
        primaryButton.setAllCaps(false);
        primaryButton.setTextColor(Color.parseColor("#0D0E11"));
        primaryButton.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        primaryButton.setTypeface(Typeface.DEFAULT_BOLD);
        primaryButton.setBackground(makeButtonDrawable("#FFD400"));
        primaryButton.setPadding(dp(16), dp(17), dp(16), dp(17));
        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        btnLp.bottomMargin = dp(10);
        root.addView(primaryButton, btnLp);

        // Secondary action button
        secondaryButton = new Button(this);
        secondaryButton.setAllCaps(false);
        secondaryButton.setTextColor(Color.parseColor("#E4E4E7"));
        secondaryButton.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        secondaryButton.setBackground(makeButtonDrawable("#1E2028"));
        secondaryButton.setPadding(dp(14), dp(13), dp(14), dp(13));
        LinearLayout.LayoutParams secLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        secLp.bottomMargin = dp(24);
        root.addView(secondaryButton, secLp);

        // Spacer to push accordion cleanly down
        View spacer = new View(this);
        LinearLayout.LayoutParams spLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        root.addView(spacer, spLp);

        // Collapsible Log Accordion (collapsed by default)
        logToggleView = new TextView(this);
        logToggleView.setText("▸ Лог");
        logToggleView.setTextColor(Color.parseColor("#71717A"));
        logToggleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        logToggleView.setPadding(dp(4), dp(10), dp(4), dp(8));
        logToggleView.setOnClickListener(v -> toggleLogAccordion());
        root.addView(logToggleView);

        logContainer = new LinearLayout(this);
        logContainer.setOrientation(LinearLayout.VERTICAL);
        logContainer.setVisibility(View.GONE);
        root.addView(logContainer);

        logScrollView = new ScrollView(this);
        logScrollView.setBackground(makeCardDrawable("#090A0D", "#27272A"));
        logScrollView.setPadding(dp(10), dp(10), dp(10), dp(10));
        LinearLayout.LayoutParams lsLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(160));
        lsLp.bottomMargin = dp(8);
        logContainer.addView(logScrollView, lsLp);

        logView = new TextView(this);
        logView.setTextColor(Color.parseColor("#D4D4D8"));
        logView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        logView.setTypeface(Typeface.MONOSPACE);
        logScrollView.addView(logView);

        Button copyBtn = new Button(this);
        copyBtn.setText("Копіювати лог");
        copyBtn.setAllCaps(false);
        copyBtn.setTextColor(Color.parseColor("#A1A1AA"));
        copyBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        copyBtn.setBackground(makeButtonDrawable("#1A1C22"));
        copyBtn.setPadding(dp(12), dp(8), dp(12), dp(8));
        copyBtn.setMinHeight(0);
        copyBtn.setMinimumHeight(0);
        copyBtn.setOnClickListener(v -> copyLogToClipboard());
        LinearLayout.LayoutParams cpLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cpLp.gravity = Gravity.END;
        logContainer.addView(copyBtn, cpLp);

        setContentView(rootScroll);
    }

    private void toggleLogAccordion() {
        logExpanded = !logExpanded;
        logToggleView.setText(logExpanded ? "▾ Лог" : "▸ Лог");
        logContainer.setVisibility(logExpanded ? View.VISIBLE : View.GONE);
        if (logExpanded) {
            logScrollView.post(() -> logScrollView.fullScroll(View.FOCUS_DOWN));
        }
    }

    private void refreshState() {
        UsbDevice device = ScsiSafeStop.findTargetMassStorageDevice(usbManager);
        StorageVolume removableVol = findRemovableVolume();
        boolean isMounted = removableVol != null && (
                Environment.MEDIA_MOUNTED.equals(removableVol.getState())
                        || Environment.MEDIA_MOUNTED_READ_ONLY.equals(removableVol.getState())
                        || Environment.MEDIA_CHECKING.equals(removableVol.getState()));

        if (device != null) {
            String key = device.getDeviceName() + ":" + device.getVendorId() + ":" + device.getProductId();
            if (!key.equals(lastDeviceKey)) {
                lastDeviceKey = key;
                if (activeLock != null && !device.getDeviceName().equals(activeLock.deviceName)) {
                    releaseActiveLock("новий USB-пристрій");
                }
                autoStoppedForCurrentSession = (activeLock != null);
                appendLog(String.format(Locale.US, "USB: %04X:%04X (%s)",
                        device.getVendorId(), device.getProductId(),
                        device.getProductName() != null ? device.getProductName() : "Mass Storage"));
            }
        } else {
            if (activeLock != null) {
                releaseActiveLock("USB відключено");
            }
            cancelNotification();
            lastDeviceKey = null;
            wasRemovableMounted = false;
            autoStoppedForCurrentSession = false;
        }

        // Locked & sleeping state (safe to unplug)
        if (activeLock != null && device != null && !isWorking) {
            String devName = device.getProductName() != null ? device.getProductName() : "USB SSD";
            statusCard.setBackground(makeCardDrawable("#062E1F", "#22C55E"));
            statusTitleView.setText("✅ SSD спить — можна витягати");
            statusDetailsView.setText(String.format(Locale.US,
                    "%s (%04X:%04X)\nUSB заблоковано від пробудження. Витягніть кабель.",
                    devName, device.getVendorId(), device.getProductId()));
            primaryButton.setText("Можна витягати кабель");
            primaryButton.setEnabled(false);
            primaryButton.setBackground(makeButtonDrawable("#22C55E"));
            primaryButton.setTextColor(Color.parseColor("#042F1A"));

            secondaryButton.setVisibility(View.VISIBLE);
            secondaryButton.setEnabled(true);
            secondaryButton.setText("Розбудити диск назад");
            secondaryButton.setOnClickListener(v -> {
                releaseActiveLock("розблоковано вручну");
                autoStoppedForCurrentSession = false;
                refreshState();
            });

            updateNotification("SLEEP", "SSD спить ✅", "Можна безпечно витягати кабель", false);
            return;
        }

        // Auto-stop immediately when Android finishes Eject (MOUNTED -> UNMOUNTED)
        if (wasRemovableMounted && !isMounted && device != null && !isWorking && !autoStoppedForCurrentSession) {
            wasRemovableMounted = false;
            autoStoppedForCurrentSession = true;
            appendLog("Системний Eject виявлено → зупиняю NVMe...");
            requestPermissionAndStop(device);
            return;
        }

        if (isMounted) {
            wasRemovableMounted = true;
        }

        if (isWorking) {
            statusCard.setBackground(makeCardDrawable("#1C1A12", "#FFD400"));
            statusTitleView.setText("⏳ Зупиняю NVMe...");
            statusDetailsView.setText("Надсилаю SYNCHRONIZE CACHE + START STOP UNIT...");
            primaryButton.setEnabled(false);
            secondaryButton.setEnabled(false);
            return;
        }

        if (device == null) {
            statusCard.setBackground(makeCardDrawable("#16181D", "#27272A"));
            statusTitleView.setText("Диск не підключено");
            statusDetailsView.setText("Підключіть SHARGE Disk Pro 2 до Pixel.");
            primaryButton.setText("Очікую підключення...");
            primaryButton.setEnabled(false);
            primaryButton.setBackground(makeButtonDrawable("#27272A"));
            primaryButton.setTextColor(Color.parseColor("#71717A"));
            secondaryButton.setVisibility(View.GONE);
            cancelNotification();
            return;
        }

        boolean hasPerm = usbManager.hasPermission(device);
        String devName = device.getProductName() != null ? device.getProductName() : "USB SSD";
        String volDesc = removableVol != null
                ? removableVol.getDescription(this) + " (" + removableVol.getState() + ")"
                : "відмонтовано";

        statusDetailsView.setText(String.format(Locale.US,
                "%s (%04X:%04X)\nТом: %s\nUSB-доступ: %s",
                devName, device.getVendorId(), device.getProductId(),
                volDesc, hasPerm ? "є" : "потрібен"));

        if (isMounted) {
            statusCard.setBackground(makeCardDrawable("#1A1912", "#FFD400"));
            statusTitleView.setText("Диск активний");
            primaryButton.setText("Відкрити Eject у Сховищі");
            primaryButton.setEnabled(true);
            primaryButton.setBackground(makeButtonDrawable("#FFD400"));
            primaryButton.setTextColor(Color.parseColor("#0D0E11"));
            primaryButton.setOnClickListener(v -> openStorageSettings());

            if (!hasPerm) {
                secondaryButton.setVisibility(View.VISIBLE);
                secondaryButton.setEnabled(true);
                secondaryButton.setText("Дати USB-доступ заздалегідь");
                secondaryButton.setOnClickListener(v -> requestUsbPermissionOnly(device));
            } else {
                secondaryButton.setVisibility(View.GONE);
            }

            updateNotification("MOUNTED", "SSD підключено",
                    "Спочатку натисніть системний Eject, потім зупиніть NVMe", false);
        } else {
            statusCard.setBackground(makeCardDrawable("#161A22", "#FFD400"));
            statusTitleView.setText("Готово до зупинки NVMe");
            primaryButton.setText("Усипити SSD");
            primaryButton.setEnabled(true);
            primaryButton.setBackground(makeButtonDrawable("#FFD400"));
            primaryButton.setTextColor(Color.parseColor("#0D0E11"));
            primaryButton.setOnClickListener(v -> requestPermissionAndStop(device));
            secondaryButton.setVisibility(View.GONE);

            updateNotification("READY", "Готово до зупинки NVMe",
                    "Натисніть «Усипити SSD» перед витягуванням кабелю", true);
        }
    }

    private StorageVolume findRemovableVolume() {
        if (storageManager == null) return null;
        List<StorageVolume> volumes = storageManager.getStorageVolumes();
        for (StorageVolume vol : volumes) {
            if (vol.isRemovable()) {
                return vol;
            }
        }
        return null;
    }

    private void openStorageSettings() {
        try {
            startActivity(new Intent(Settings.ACTION_INTERNAL_STORAGE_SETTINGS));
        } catch (Exception e) {
            Toast.makeText(this, "Натисніть Eject у шторці сповіщень", Toast.LENGTH_SHORT).show();
        }
    }

    private void requestUsbPermissionOnly(UsbDevice device) {
        pendingStopAfterPermission = false;
        requestPermissionInternal(device);
    }

    private void requestPermissionAndStop(UsbDevice device) {
        if (device == null) return;
        if (usbManager.hasPermission(device)) {
            runSafeStop(device);
        } else {
            pendingStopAfterPermission = true;
            requestPermissionInternal(device);
        }
    }

    private void requestPermissionInternal(UsbDevice device) {
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 31) {
            flags |= PendingIntent.FLAG_MUTABLE;
        }
        Intent permIntent = new Intent(ACTION_USB_PERMISSION);
        permIntent.setPackage(getPackageName());
        PendingIntent pi = PendingIntent.getBroadcast(this, 0, permIntent, flags);
        appendLog("Запитую USB-дозвіл...");
        usbManager.requestPermission(device, pi);
    }

    private void runSafeStop(UsbDevice device) {
        if (isWorking || device == null) return;
        releaseActiveLock("перезапуск");
        isWorking = true;
        refreshState();

        executor.execute(() -> {
            ScsiSafeStop engine = new ScsiSafeStop();
            ScsiSafeStop.Result res = engine.executeSafeStop(
                    usbManager, device, ScsiSafeStop.MODE_MACOS_EJECT,
                    msg -> handler.post(() -> appendLog(msg)));

            handler.post(() -> {
                isWorking = false;
                if (res.success) {
                    activeLock = res.heldLock;
                    ensureAppDetachCleanupRegistered();
                    autoStoppedForCurrentSession = true;
                    vibrateSuccess();
                } else {
                    statusCard.setBackground(makeCardDrawable("#3B0A0A", "#EF4444"));
                    statusTitleView.setText("Помилка зупинки");
                    Toast.makeText(this, res.summary, Toast.LENGTH_LONG).show();
                }
                refreshState();
            });
        });
    }

    private void ensureAppDetachCleanupRegistered() {
        if (detachCleanupReceiver != null) return;
        final Context appCtx = getApplicationContext();
        detachCleanupReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(intent.getAction())) {
                    ScsiSafeStop.HeldLock lock = activeLock;
                    activeLock = null;
                    if (lock != null) {
                        lock.release();
                    }
                    NotificationManager nm = (NotificationManager) appCtx.getSystemService(Context.NOTIFICATION_SERVICE);
                    if (nm != null) {
                        nm.cancel(NOTIF_ID);
                    }
                }
            }
        };
        IntentFilter f = new IntentFilter(UsbManager.ACTION_USB_DEVICE_DETACHED);
        if (Build.VERSION.SDK_INT >= 33) {
            appCtx.registerReceiver(detachCleanupReceiver, f, Context.RECEIVER_EXPORTED);
        } else {
            appCtx.registerReceiver(detachCleanupReceiver, f);
        }
    }

    private void releaseActiveLock(String reason) {
        ScsiSafeStop.HeldLock lock = activeLock;
        activeLock = null;
        if (lock != null) {
            lock.release();
            appendLog("USB-блокування знято (" + reason + ").");
        }
    }

    private void createNotificationChannel() {
        if (notificationManager == null) return;
        NotificationChannel ch = new NotificationChannel(
                NOTIF_CHANNEL_ID, "Статус SSD", NotificationManager.IMPORTANCE_LOW);
        ch.setDescription("Мінімальний статус підключення та безпечного вимкнення SSD");
        ch.setShowBadge(false);
        notificationManager.createNotificationChannel(ch);
    }

    private void requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_POST_NOTIF);
            }
        }
    }

    private void updateNotification(String stateKey, String title, String text, boolean showStopAction) {
        if (notificationManager == null) return;
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            return;
        }
        if (stateKey.equals(lastNotifState)) return;
        lastNotifState = stateKey;

        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        Intent openIntent = new Intent(this, MainActivity.class);
        openIntent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent openPi = PendingIntent.getActivity(this, 1, openIntent, piFlags);

        Notification.Builder builder = new Notification.Builder(this, NOTIF_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notif_eject)
                .setColor(Color.parseColor("#FFD400"))
                .setContentTitle(title)
                .setContentText(text)
                .setContentIntent(openPi)
                .setOngoing(true)
                .setOnlyAlertOnce(true);

        if (showStopAction) {
            Intent stopIntent = new Intent(this, MainActivity.class);
            stopIntent.setAction(ACTION_NOTIF_STOP);
            stopIntent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            PendingIntent stopPi = PendingIntent.getActivity(this, 2, stopIntent, piFlags);
            builder.addAction(new Notification.Action.Builder(null, "Усипити SSD", stopPi).build());
        }

        notificationManager.notify(NOTIF_ID, builder.build());
    }

    private void cancelNotification() {
        lastNotifState = "";
        if (notificationManager != null) {
            notificationManager.cancel(NOTIF_ID);
        }
    }

    private void vibrateSuccess() {
        try {
            Vibrator v = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
            if (v != null && v.hasVibrator()) {
                v.vibrate(VibrationEffect.createOneShot(120, VibrationEffect.DEFAULT_AMPLITUDE));
            }
        } catch (Exception ignored) {
        }
    }

    private void appendLog(String msg) {
        logBuffer.append("[").append(timeFmt.format(new Date())).append("] ").append(msg).append("\n");
        if (logView != null) {
            logView.setText(logBuffer.toString());
            if (logExpanded) {
                logScrollView.post(() -> logScrollView.fullScroll(View.FOCUS_DOWN));
            }
        }
    }

    private void copyLogToClipboard() {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("SSD Eject Log", logBuffer.toString()));
            Toast.makeText(this, "Лог скопійовано", Toast.LENGTH_SHORT).show();
        }
    }

    private GradientDrawable makeCardDrawable(String bgHex, String strokeHex) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(Color.parseColor(bgHex));
        d.setCornerRadius(dp(16));
        d.setStroke(dp(1), Color.parseColor(strokeHex));
        return d;
    }

    private GradientDrawable makeButtonDrawable(String bgHex) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(Color.parseColor(bgHex));
        d.setCornerRadius(dp(14));
        return d;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
