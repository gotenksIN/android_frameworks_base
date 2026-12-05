/*
 * Copyright (C) 2023 ArrowOS
 * Copyright (C) 2026 Paranoid Android
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.server;

import static android.os.PowerManager.ACTION_POWER_SAVE_MODE_CHANGED;
import static android.provider.Settings.Global.MOBILE_DATA;
import static android.provider.Settings.Global.SMART_5G;
import static android.telephony.SubscriptionManager.INVALID_SUBSCRIPTION_ID;
import static android.telephony.TelephonyManager.ACTION_DEFAULT_DATA_SUBSCRIPTION_CHANGED;
import static android.telephony.TelephonyManager.ALLOWED_NETWORK_TYPES_REASON_POWER;
import static android.telephony.TelephonyManager.ALLOWED_NETWORK_TYPES_REASON_USER;

import android.app.ActivityManager;
import android.app.AlarmManager;
import android.app.UidObserver;
import android.content.BroadcastReceiver;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.database.ContentObserver;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.TetheringManager;
import android.net.TrafficStats;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerExecutor;
import android.os.PowerManager;
import android.os.Process;
import android.os.RemoteException;
import android.os.SystemClock;
import android.os.UserHandle;
import android.provider.Settings;
import android.telephony.AccessNetworkConstants;
import android.telephony.DataSpecificRegistrationInfo;
import android.telephony.NetworkRegistrationInfo;
import android.telephony.ServiceState;
import android.telephony.SubscriptionManager;
import android.telephony.TelephonyCallback;
import android.telephony.TelephonyManager;
import android.util.Slog;
import android.util.SparseArray;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Executor;

/* Not smart enough yet, but we're getting there */
public class Smart5gService extends SystemService {

    private static final String TAG = "Smart5gService";
    private static final boolean DEBUG = Build.IS_DEBUGGABLE;

    private static final long DISABLE_DELAY_MS = 5_000;
    private static final long DISABLE_COOLDOWN_MS = 60_000;
    private static final long POST_CALL_GUARD_MS = 4_000;
    private static final long CALL_STATE_RETRY_DELAY_MS = 2_000;
    private static final int MAX_CALL_STATE_RETRIES = 3;
    private static final long TRAFFIC_POLL_INTERVAL_MS = 3_000;
    private static final long TRAFFIC_THRESHOLD_BYTES_PER_SECOND = 1024 * 1024L;
    private static final long TRAFFIC_MARGIN_BYTES_PER_SECOND = 200 * 1024L;
    private static final long TRAFFIC_HIGH_BYTES_PER_SECOND =
            TRAFFIC_THRESHOLD_BYTES_PER_SECOND + TRAFFIC_MARGIN_BYTES_PER_SECOND;
    private static final long TRAFFIC_LOW_BYTES_PER_SECOND =
            TRAFFIC_THRESHOLD_BYTES_PER_SECOND - TRAFFIC_MARGIN_BYTES_PER_SECOND;

    private static final int DEFAULT_NETWORK_NONE = 0;
    private static final int DEFAULT_NETWORK_CELLULAR = 1;
    private static final int DEFAULT_NETWORK_NON_CELLULAR = 2;
    private static final int CALL_STATE_UNINITIALIZED = -1;
    private static final int RADIO_POWER_UNINITIALIZED = -1;
    private static final int NR_MODE_UNKNOWN = 0;
    private static final int NR_MODE_NONE = 1;
    private static final int NR_MODE_NSA = 2;
    private static final int NR_MODE_SA = 3;
    private static final int RESTRICTION_NONE = 0;
    private static final int RESTRICTION_ENDC = 1;
    private static final int RESTRICTION_POWER = 2;
    private static final int ENDC_RESULT_SUCCESS = 0;
    private static final int ENDC_RESULT_UNCHANGED = 1;
    private static final int ENDC_RESULT_UNSUPPORTED = 2;
    private static final int ENDC_RESULT_TRANSIENT_ERROR = 3;

    private final Context mContext;
    private final ServiceThread mHandlerThread;
    private final Handler mHandler;
    private final Executor mHandlerExecutor;
    private final SparseArray<SubscriptionState> mSubscriptions = new SparseArray<>();
    private final List<Runnable> mRuntimeCleanupActions = new ArrayList<>();
    private final Map<String, Long> mInterfaceByteBaselines = new HashMap<>();
    private final Map<String, Boolean> mGamePackageCache = new HashMap<>();
    private final Set<Integer> mForegroundGameUids = new HashSet<>();

    private TelephonyManager mTelephonyManager;
    private SubscriptionManager mSubManager;
    private ConnectivityManager mConnectivityManager;
    private TetheringManager mTetheringManager;
    private PowerManager mPowerManager;
    private AlarmManager mAlarmManager;

    private boolean mIsInteractive;
    private boolean mIsDeviceIdleMode;
    private boolean mIsPowerSaveMode;
    private boolean mIsThermalRestricted;
    private boolean mHasTetheredInterfaces;
    private boolean mIsTetheringUpstreamCellular;
    private boolean mIsTetheringActive;
    private boolean mIsGameActive;
    private boolean mIsHighTraffic = true;
    private boolean mIsTrafficMonitoring;
    private boolean mIsRuntimeMonitoringActive;
    private int mDefaultNetworkState = DEFAULT_NETWORK_NONE;
    private int mActiveDataSubId = INVALID_SUBSCRIPTION_ID;
    private boolean mHasActiveDataSubIdCallback;
    private Network mDefaultNetwork;
    private LinkProperties mDefaultLinkProperties;
    private List<String> mCellularInterfaces = List.of();
    private long mLastTrafficSampleElapsed;
    private boolean mIsPostCallGuardActive;

    private final Runnable mPostCallGuardRunnable = () -> {
        mIsPostCallGuardActive = false;
        if (!mIsRuntimeMonitoringActive) {
            return;
        }
        dlog("Post-call guard ended");
        reevaluate();
    };

    private final PowerManager.OnThermalStatusChangedListener mThermalStatusListener = status -> {
        if (!mIsRuntimeMonitoringActive) {
            return;
        }
        final boolean restricted = status >= PowerManager.THERMAL_STATUS_SEVERE;
        if (restricted == mIsThermalRestricted) {
            return;
        }
        mIsThermalRestricted = restricted;
        dlog("Thermal restriction active: " + restricted);
        reevaluate();
    };

    private final ContentObserver mSmart5gSettingObserver;
    private final ContentObserver mMobileDataSettingObserver;

    private final BroadcastReceiver mIntentReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (!mIsRuntimeMonitoringActive) {
                return;
            }
            final String action = intent.getAction();
            dlog("received intent: " + action);
            switch (action) {
                case Intent.ACTION_SCREEN_ON:
                    mIsInteractive = mPowerManager.isInteractive();
                    mIsHighTraffic = true;
                    cancelAllPendingDisables();
                    reevaluate();
                    break;
                case Intent.ACTION_SCREEN_OFF:
                    mIsInteractive = mPowerManager.isInteractive();
                    reevaluate();
                    break;
                case PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED:
                    mIsDeviceIdleMode = mPowerManager.isDeviceIdleMode();
                    reevaluate();
                    break;
                case ACTION_POWER_SAVE_MODE_CHANGED:
                    mIsPowerSaveMode = mPowerManager.isPowerSaveMode();
                    reevaluate();
                    break;
                case ACTION_DEFAULT_DATA_SUBSCRIPTION_CHANGED:
                    refreshActiveDataSubIdFromFallback();
                    break;
                default:
                    Slog.e(TAG, "Unhandled intent: " + action);
            }
        }
    };

    private final ConnectivityManager.NetworkCallback mDefaultNetworkCallback =
            new ConnectivityManager.NetworkCallback() {
        @Override
        public void onAvailable(Network network) {
            if (!mIsRuntimeMonitoringActive) {
                return;
            }
            if (!network.equals(mDefaultNetwork)) {
                mDefaultNetwork = network;
                mDefaultLinkProperties = null;
                mDefaultNetworkState = DEFAULT_NETWORK_NONE;
                setCellularInterfaces(List.of());
            }
        }

        @Override
        public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
            if (!mIsRuntimeMonitoringActive) {
                return;
            }
            if (network.equals(mDefaultNetwork)) {
                updateDefaultNetworkState(network, caps);
            }
        }

        @Override
        public void onLinkPropertiesChanged(Network network, LinkProperties linkProperties) {
            if (!mIsRuntimeMonitoringActive || !network.equals(mDefaultNetwork)) {
                return;
            }
            mDefaultLinkProperties = linkProperties;
            updateCellularInterface(network, linkProperties);
        }

        @Override
        public void onLost(Network network) {
            if (!mIsRuntimeMonitoringActive || !network.equals(mDefaultNetwork)) {
                return;
            }
            dlog("Default network lost");
            mDefaultNetwork = null;
            mDefaultLinkProperties = null;
            mDefaultNetworkState = DEFAULT_NETWORK_NONE;
            setCellularInterfaces(List.of());
            reevaluate();
        }
    };

    private final SubscriptionManager.OnSubscriptionsChangedListener mSubListener =
            new SubscriptionManager.OnSubscriptionsChangedListener() {
        @Override
        public void onSubscriptionsChanged() {
            updateSubscriptions();
        }
    };

    private final ActiveDataSubscriptionCallback mActiveDataSubscriptionCallback =
            new ActiveDataSubscriptionCallback();

    private final UidObserver mUidObserver = new UidObserver() {
        @Override
        public void onUidStateChanged(int uid, int procState, long procStateSeq, int capability) {
            mHandler.post(() -> handleUidStateChanged(uid, procState));
        }

        @Override
        public void onUidGone(int uid, boolean disabled) {
            mHandler.post(() -> handleUidGone(uid));
        }
    };

    private final BroadcastReceiver mPackageReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (!mIsRuntimeMonitoringActive) {
                return;
            }
            if (intent.getData() != null) {
                mGamePackageCache.remove(intent.getData().getSchemeSpecificPart());
            }
            final int uid = intent.getIntExtra(Intent.EXTRA_UID, Process.INVALID_UID);
            if (uid != Process.INVALID_UID) {
                if (mForegroundGameUids.contains(uid) && !isGameUid(uid)) {
                    mForegroundGameUids.remove(uid);
                    updateGameActiveState();
                }
            } else if (!mForegroundGameUids.isEmpty()
                    && mForegroundGameUids.removeIf(fgUid -> !isGameUid(fgUid))) {
                updateGameActiveState();
            }
        }
    };

    private final TetheringManager.TetheringEventCallback mTetheringEventCallback =
            new TetheringManager.TetheringEventCallback() {
        @Override
        public void onTetheredInterfacesChanged(List<String> interfaces) {
            if (!mIsRuntimeMonitoringActive) {
                return;
            }
            mHasTetheredInterfaces = interfaces != null && !interfaces.isEmpty();
            updateTetheringActiveState();
        }

        @Override
        public void onUpstreamChanged(Network network) {
            if (!mIsRuntimeMonitoringActive) {
                return;
            }
            boolean cellular = false;
            if (network != null) {
                try {
                    final NetworkCapabilities caps =
                            mConnectivityManager.getNetworkCapabilities(network);
                    cellular = caps != null
                            && caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR);
                } catch (RuntimeException e) {
                    Slog.w(TAG, "Unable to read tethering upstream capabilities", e);
                }
            }
            mIsTetheringUpstreamCellular = cellular;
            updateTetheringActiveState();
        }
    };

    private final Runnable mTrafficPollRunnable = new Runnable() {
        @Override
        public void run() {
            if (!shouldMonitorTraffic()) {
                stopTrafficMonitoring();
                return;
            }

            final long now = SystemClock.elapsedRealtime();
            final long timeDelta = now - mLastTrafficSampleElapsed;
            long totalDelta = 0;
            boolean hasValidDelta = false;
            for (String interfaceName : mCellularInterfaces) {
                final long rxBytes;
                final long txBytes;
                try {
                    rxBytes = TrafficStats.getRxBytes(interfaceName);
                    txBytes = TrafficStats.getTxBytes(interfaceName);
                } catch (RuntimeException e) {
                    Slog.w(TAG, "Unable to read traffic stats for " + interfaceName, e);
                    mInterfaceByteBaselines.remove(interfaceName);
                    continue;
                }
                if (rxBytes < 0 || txBytes < 0) {
                    mInterfaceByteBaselines.remove(interfaceName);
                    continue;
                }
                final long currentBytes = rxBytes + txBytes;
                final Long previousBytes = mInterfaceByteBaselines.put(interfaceName, currentBytes);
                if (previousBytes != null && currentBytes >= previousBytes) {
                    totalDelta += currentBytes - previousBytes;
                    hasValidDelta = true;
                }
            }
            if (hasValidDelta && timeDelta > 0) {
                final long bytesPerSecond = (long) (totalDelta * 1000.0 / timeDelta);
                final boolean wasHighTraffic = mIsHighTraffic;
                if (bytesPerSecond >= TRAFFIC_HIGH_BYTES_PER_SECOND) {
                    mIsHighTraffic = true;
                } else if (bytesPerSecond <= TRAFFIC_LOW_BYTES_PER_SECOND) {
                    mIsHighTraffic = false;
                }
                if (wasHighTraffic != mIsHighTraffic) {
                    dlog("Mobile traffic rate=" + bytesPerSecond + " high=" + mIsHighTraffic);
                    reevaluate();
                }
            }
            mLastTrafficSampleElapsed = now;
            mHandler.postDelayed(this, TRAFFIC_POLL_INTERVAL_MS);
        }
    };

    public Smart5gService(Context context) {
        super(context);
        mContext = context;
        mHandlerThread = new ServiceThread(TAG, Process.THREAD_PRIORITY_BACKGROUND, false);
        mHandlerThread.start();
        mHandler = new Handler(mHandlerThread.getLooper());
        mHandlerExecutor = new HandlerExecutor(mHandler);
        mSmart5gSettingObserver = new ContentObserver(mHandler) {
            @Override
            public void onChange(boolean selfChange) {
                dlog("Smart5gSettingObserver: onChange");
                for (int i = 0; i < mSubscriptions.size(); i++) {
                    mSubscriptions.valueAt(i).smart5gEnabled = null;
                }
                updateRuntimeMonitoringState();
            }
        };
        mMobileDataSettingObserver = new ContentObserver(mHandler) {
            @Override
            public void onChange(boolean selfChange) {
                if (!mIsRuntimeMonitoringActive) {
                    return;
                }
                dlog("MobileDataSettingObserver: onChange");
                for (int i = 0; i < mSubscriptions.size(); i++) {
                    refreshDataConnectionAllowed(mSubscriptions.valueAt(i));
                }
                reevaluate();
            }
        };
    }

    @Override
    public void onStart() {
        Slog.v(TAG, "Starting Smart5gService");
        publishLocalService(Smart5gService.class, this);
    }

    @Override
    public void onBootPhase(int phase) {
        if (phase == SystemService.PHASE_SYSTEM_SERVICES_READY) {
            mHandler.post(this::initializeSystemServices);
        } else if (phase == SystemService.PHASE_BOOT_COMPLETED) {
            mHandler.post(this::startMonitoring);
        }
    }

    private void initializeSystemServices() {
        mTelephonyManager = mContext.getSystemService(TelephonyManager.class);
        mSubManager = mContext.getSystemService(SubscriptionManager.class);
        mConnectivityManager = mContext.getSystemService(ConnectivityManager.class);
        mTetheringManager = mContext.getSystemService(TetheringManager.class);
        mPowerManager = mContext.getSystemService(PowerManager.class);
        mAlarmManager = mContext.getSystemService(AlarmManager.class);
    }

    private void startMonitoring() {
        dlog("onBootPhase PHASE_BOOT_COMPLETED");
        mSubManager.addOnSubscriptionsChangedListener(mHandlerExecutor, mSubListener);
        updateSubscriptions();
    }

    private boolean shouldKeepRuntimeMonitorsActive() {
        for (int i = 0; i < mSubscriptions.size(); i++) {
            final SubscriptionState sub = mSubscriptions.valueAt(i);
            if (isEnabled(sub.subId) || sub.appliedRestriction != RESTRICTION_NONE) {
                return true;
            }
        }
        return false;
    }

    private void updateRuntimeMonitoringState() {
        if (shouldKeepRuntimeMonitorsActive()) {
            if (!mIsRuntimeMonitoringActive) {
                registerRuntimeMonitors();
            } else {
                retryFailedCallStateSubscriptions();
            }
            reevaluate();
        } else {
            unregisterRuntimeMonitors();
        }
    }

    private void addRuntimeCleanup(String label, Runnable action) {
        mRuntimeCleanupActions.add(() -> {
            try {
                action.run();
            } catch (RuntimeException e) {
                Slog.w(TAG, "Unable to unregister " + label, e);
            }
        });
    }

    private void registerRuntimeMonitors() {
        if (mIsRuntimeMonitoringActive) {
            return;
        }
        dlog("Registering runtime monitors");
        mIsRuntimeMonitoringActive = true;
        mIsInteractive = mPowerManager.isInteractive();
        mIsDeviceIdleMode = mPowerManager.isDeviceIdleMode();
        mIsPowerSaveMode = mPowerManager.isPowerSaveMode();
        mActiveDataSubId = SubscriptionManager.getDefaultDataSubscriptionId();
        mHasActiveDataSubIdCallback = false;
        mIsHighTraffic = true;

        final IntentFilter filter = new IntentFilter(ACTION_POWER_SAVE_MODE_CHANGED);
        filter.addAction(Intent.ACTION_SCREEN_ON);
        filter.addAction(Intent.ACTION_SCREEN_OFF);
        filter.addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED);
        filter.addAction(ACTION_DEFAULT_DATA_SUBSCRIPTION_CHANGED);
        mContext.registerReceiver(mIntentReceiver, filter, null, mHandler);
        addRuntimeCleanup("intent receiver", () -> mContext.unregisterReceiver(mIntentReceiver));

        try {
            mConnectivityManager.registerSystemDefaultNetworkCallback(
                    mDefaultNetworkCallback, mHandler);
            addRuntimeCleanup("default network callback",
                    () -> mConnectivityManager.unregisterNetworkCallback(mDefaultNetworkCallback));
        } catch (RuntimeException e) {
            Slog.w(TAG, "Unable to monitor default network", e);
        }
        try {
            mIsThermalRestricted = mPowerManager.getCurrentThermalStatus()
                    >= PowerManager.THERMAL_STATUS_SEVERE;
            mPowerManager.addThermalStatusListener(mHandlerExecutor, mThermalStatusListener);
            addRuntimeCleanup("thermal status listener",
                    () -> mPowerManager.removeThermalStatusListener(mThermalStatusListener));
        } catch (RuntimeException e) {
            Slog.w(TAG, "Unable to monitor thermal status", e);
        }
        try {
            mTelephonyManager.registerTelephonyCallback(
                    mHandlerExecutor, mActiveDataSubscriptionCallback);
            addRuntimeCleanup("active data subscription callback",
                    () -> mTelephonyManager.unregisterTelephonyCallback(
                            mActiveDataSubscriptionCallback));
        } catch (RuntimeException e) {
            Slog.w(TAG, "Unable to monitor active data subscription", e);
        }
        if (mTetheringManager != null) {
            try {
                mTetheringManager.registerTetheringEventCallback(
                        mHandlerExecutor, mTetheringEventCallback);
                addRuntimeCleanup("tethering callback",
                        () -> mTetheringManager.unregisterTetheringEventCallback(
                                mTetheringEventCallback));
            } catch (RuntimeException e) {
                Slog.w(TAG, "Unable to monitor tethering", e);
            }
        }
        try {
            ActivityManager.getService().registerUidObserver(mUidObserver,
                    ActivityManager.UID_OBSERVER_PROCSTATE | ActivityManager.UID_OBSERVER_GONE,
                    ActivityManager.PROCESS_STATE_TOP, null);
            addRuntimeCleanup("uid observer", () -> {
                try {
                    ActivityManager.getService().unregisterUidObserver(mUidObserver);
                } catch (RemoteException e) {
                    Slog.w(TAG, "Unable to unregister uid observer", e);
                }
            });
            seedForegroundGameUids();
        } catch (RemoteException | RuntimeException e) {
            Slog.w(TAG, "Unable to monitor foreground games", e);
        }
        final IntentFilter packageFilter = new IntentFilter();
        packageFilter.addAction(Intent.ACTION_PACKAGE_ADDED);
        packageFilter.addAction(Intent.ACTION_PACKAGE_CHANGED);
        packageFilter.addAction(Intent.ACTION_PACKAGE_REMOVED);
        packageFilter.addAction(Intent.ACTION_PACKAGE_REPLACED);
        packageFilter.addDataScheme("package");
        mContext.registerReceiverForAllUsers(mPackageReceiver, packageFilter, null, mHandler);
        addRuntimeCleanup("package receiver", () -> mContext.unregisterReceiver(mPackageReceiver));

        registerPerSubscriptionRuntimeMonitors();
    }

    private void unregisterRuntimeMonitors() {
        if (!mIsRuntimeMonitoringActive) {
            return;
        }
        dlog("Unregistering runtime monitors");
        mIsRuntimeMonitoringActive = false;
        cancelPostCallGuard();
        cancelAllPendingDisables();
        stopTrafficMonitoring();
        unregisterSubscriptionCallbacks();
        mContext.getContentResolver().unregisterContentObserver(mMobileDataSettingObserver);
        for (int i = mRuntimeCleanupActions.size() - 1; i >= 0; i--) {
            mRuntimeCleanupActions.get(i).run();
        }
        mRuntimeCleanupActions.clear();

        mForegroundGameUids.clear();
        mGamePackageCache.clear();
        mIsGameActive = false;
        mHasTetheredInterfaces = false;
        mIsTetheringUpstreamCellular = false;
        mIsTetheringActive = false;
        mIsThermalRestricted = false;
        mDefaultNetwork = null;
        mDefaultLinkProperties = null;
        mDefaultNetworkState = DEFAULT_NETWORK_NONE;
        mCellularInterfaces = List.of();
        mIsHighTraffic = true;
        mHasActiveDataSubIdCallback = false;
        mActiveDataSubId = INVALID_SUBSCRIPTION_ID;
    }

    private void registerPerSubscriptionRuntimeMonitors() {
        final ContentResolver resolver = mContext.getContentResolver();
        resolver.unregisterContentObserver(mMobileDataSettingObserver);
        for (int i = 0; i < mSubscriptions.size(); i++) {
            final SubscriptionState sub = mSubscriptions.valueAt(i);
            resolver.registerContentObserver(Settings.Global.getUriFor(MOBILE_DATA + sub.subId),
                    false, mMobileDataSettingObserver, UserHandle.USER_ALL);
            registerSubscriptionCallback(sub);
        }
    }

    private void handleUidStateChanged(int uid, int procState) {
        if (!mIsRuntimeMonitoringActive) {
            return;
        }
        if (procState == ActivityManager.PROCESS_STATE_TOP && isGameUid(uid)) {
            mForegroundGameUids.add(uid);
        } else {
            mForegroundGameUids.remove(uid);
        }
        updateGameActiveState();
    }

    private void handleUidGone(int uid) {
        if (!mIsRuntimeMonitoringActive) {
            return;
        }
        mForegroundGameUids.remove(uid);
        updateGameActiveState();
    }

    private void seedForegroundGameUids() throws RemoteException {
        final List<ActivityManager.RunningAppProcessInfo> runningProcesses =
                ActivityManager.getService().getRunningAppProcesses();
        if (runningProcesses == null) {
            return;
        }
        for (ActivityManager.RunningAppProcessInfo process : runningProcesses) {
            if (process.processState == ActivityManager.PROCESS_STATE_TOP
                    && isGameUid(process.uid)) {
                mForegroundGameUids.add(process.uid);
            }
        }
        mIsGameActive = !mForegroundGameUids.isEmpty();
    }

    private boolean isGameUid(int uid) {
        final PackageManager packageManager = mContext.getPackageManager();
        final String[] packages = packageManager.getPackagesForUid(uid);
        if (packages == null) {
            return false;
        }
        for (String packageName : packages) {
            final Boolean cached = mGamePackageCache.get(packageName);
            if (cached != null) {
                if (cached) {
                    return true;
                }
                continue;
            }

            boolean isGame = false;
            try {
                final ApplicationInfo appInfo = packageManager.getApplicationInfoAsUser(
                        packageName, 0, UserHandle.getUserId(uid));
                isGame = appInfo.category == ApplicationInfo.CATEGORY_GAME
                        || (appInfo.flags & ApplicationInfo.FLAG_IS_GAME) != 0;
                mGamePackageCache.put(packageName, isGame);
            } catch (PackageManager.NameNotFoundException e) {
                dlog("Unable to classify package " + packageName);
            }
            if (isGame) {
                return true;
            }
        }
        return false;
    }

    private void updateGameActiveState() {
        final boolean isGameActive = !mForegroundGameUids.isEmpty();
        if (isGameActive == mIsGameActive) {
            return;
        }
        mIsGameActive = isGameActive;
        dlog("Foreground game active: " + mIsGameActive);
        reevaluate();
    }

    private void updateTetheringActiveState() {
        final boolean active = mHasTetheredInterfaces && mIsTetheringUpstreamCellular;
        if (active == mIsTetheringActive) {
            return;
        }
        mIsTetheringActive = active;
        dlog("Tethering active: " + active);
        if (active) {
            cancelAllPendingDisables();
        }
        reevaluate();
    }

    private void updateDefaultNetworkState(Network network, NetworkCapabilities caps) {
        if (caps == null) {
            return;
        }
        mDefaultNetwork = network;
        final int state = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                ? DEFAULT_NETWORK_CELLULAR : DEFAULT_NETWORK_NON_CELLULAR;
        boolean interfacesChanged = false;
        if (state != DEFAULT_NETWORK_CELLULAR) {
            interfacesChanged = setCellularInterfaces(List.of());
        } else if (mDefaultLinkProperties != null) {
            interfacesChanged = setCellularInterfaces(
                    mDefaultLinkProperties.getAllInterfaceNames());
        }
        if (state == mDefaultNetworkState) {
            if (interfacesChanged) {
                reevaluate();
            }
            return;
        }
        mDefaultNetworkState = state;
        dlog("Default network is "
                + (state == DEFAULT_NETWORK_CELLULAR ? "cellular" : "non-cellular"));
        reevaluate();
    }

    private void updateCellularInterface(Network network, LinkProperties linkProperties) {
        if (!network.equals(mDefaultNetwork)
                || mDefaultNetworkState != DEFAULT_NETWORK_CELLULAR) {
            return;
        }
        if (setCellularInterfaces(
                linkProperties != null ? linkProperties.getAllInterfaceNames() : List.of())) {
            reevaluate();
        }
    }

    private boolean setCellularInterfaces(List<String> interfaceNames) {
        if (Objects.equals(interfaceNames, mCellularInterfaces)) {
            return false;
        }
        mCellularInterfaces = List.copyOf(interfaceNames);
        mIsHighTraffic = true;
        stopTrafficMonitoring();
        dlog("Cellular interfaces: " + mCellularInterfaces);
        return true;
    }

    private boolean hasSameActiveSubscriptions(int[] newSubIds) {
        if (newSubIds.length != mSubscriptions.size()) {
            return false;
        }
        for (int subId : newSubIds) {
            if (mSubscriptions.get(subId) == null) {
                return false;
            }
        }
        return true;
    }

    private void updateSubscriptions() {
        final int[] subscriptions = mSubManager.getActiveSubscriptionIdList();
        final int[] newSubIds = subscriptions != null ? subscriptions : new int[0];
        if (hasSameActiveSubscriptions(newSubIds)) {
            if (mIsRuntimeMonitoringActive) {
                retryFailedCallStateSubscriptions();
                refreshActiveDataSubIdFromFallback();
            }
            return;
        }

        dlog("Active subs changed, now: " + Arrays.toString(newSubIds));
        final SparseArray<SubscriptionState> previous = mSubscriptions.clone();
        unregisterSubscriptionCallbacks();
        cancelAllPendingDisables();
        mSubscriptions.clear();
        final ContentResolver resolver = mContext.getContentResolver();
        resolver.unregisterContentObserver(mSmart5gSettingObserver);
        resolver.unregisterContentObserver(mMobileDataSettingObserver);

        for (int subId : newSubIds) {
            final SubscriptionState oldSub = previous.get(subId);
            final SubscriptionState sub = new SubscriptionState(subId);
            if (oldSub != null) {
                sub.appliedRestriction = oldSub.appliedRestriction;
                sub.lastDisableElapsed = oldSub.lastDisableElapsed;
            }
            mSubscriptions.put(subId, sub);
            migrateLegacySettingIfNeeded(subId);
            resolver.registerContentObserver(Settings.Global.getUriFor(SMART_5G + subId), false,
                    mSmart5gSettingObserver, UserHandle.USER_ALL);
        }

        if (shouldKeepRuntimeMonitorsActive()) {
            if (mIsRuntimeMonitoringActive) {
                registerPerSubscriptionRuntimeMonitors();
            } else {
                registerRuntimeMonitors();
            }
            refreshActiveDataSubIdFromFallback();
        } else {
            unregisterRuntimeMonitors();
        }
    }

    private void retryFailedCallStateSubscriptions() {
        for (int i = 0; i < mSubscriptions.size(); i++) {
            final SubscriptionState sub = mSubscriptions.valueAt(i);
            if (sub.callStateFailed && sub.callState == CALL_STATE_UNINITIALIZED
                    && sub.callStateRetryRunnable == null) {
                sub.callStateRetryCount = 0;
                registerSubscriptionCallback(sub);
            }
        }
    }

    private void registerSubscriptionCallback(SubscriptionState sub) {
        cancelCallStateRetry(sub);
        unregisterSubscriptionCallback(sub);
        sub.userAllowedNetworkTypes = null;
        try {
            final TelephonyManager tm = mTelephonyManager.createForSubscriptionId(sub.subId);
            final SubscriptionCallback callback = new SubscriptionCallback(sub, tm);
            tm.registerTelephonyCallback(mHandlerExecutor, callback);
            sub.callback = callback;
            sub.callStateFailed = false;
            getUserAllowedNetworkTypes(tm, sub);
            scheduleCallStateRetry(sub);
        } catch (RuntimeException e) {
            Slog.w(TAG, "Unable to monitor call state for subId " + sub.subId, e);
            scheduleCallStateRetry(sub);
        }
    }

    private void scheduleCallStateRetry(SubscriptionState sub) {
        cancelCallStateRetry(sub);
        final Runnable retryRunnable = new Runnable() {
            @Override
            public void run() {
                if (sub.callStateRetryRunnable != this) {
                    return;
                }
                sub.callStateRetryRunnable = null;
                if (mSubscriptions.get(sub.subId) != sub) {
                    return;
                }
                if (sub.callback != null && sub.callState != CALL_STATE_UNINITIALIZED) {
                    sub.callStateRetryCount = 0;
                    sub.callStateFailed = false;
                    return;
                }
                if (sub.callStateRetryCount < MAX_CALL_STATE_RETRIES) {
                    sub.callStateRetryCount++;
                    dlog("Retrying call state registration for subId " + sub.subId
                            + " (attempt " + sub.callStateRetryCount + ")");
                    registerSubscriptionCallback(sub);
                } else {
                    Slog.w(TAG, "Call state uninitialized after retries for subId " + sub.subId);
                    sub.callStateFailed = true;
                    reevaluate();
                }
            }
        };
        sub.callStateRetryRunnable = retryRunnable;
        mHandler.postDelayed(retryRunnable, CALL_STATE_RETRY_DELAY_MS);
    }

    private void cancelCallStateRetry(SubscriptionState sub) {
        if (sub.callStateRetryRunnable != null) {
            mHandler.removeCallbacks(sub.callStateRetryRunnable);
            sub.callStateRetryRunnable = null;
        }
    }

    private void unregisterSubscriptionCallback(SubscriptionState sub) {
        if (sub.callback == null) {
            return;
        }
        try {
            sub.callback.mTelephonyManager.unregisterTelephonyCallback(sub.callback);
        } catch (RuntimeException e) {
            Slog.w(TAG, "Unable to unregister call state callback", e);
        }
        sub.callback = null;
    }

    private void unregisterSubscriptionCallbacks() {
        for (int i = 0; i < mSubscriptions.size(); i++) {
            final SubscriptionState sub = mSubscriptions.valueAt(i);
            cancelCallStateRetry(sub);
            sub.callStateRetryCount = 0;
            sub.callStateFailed = false;
            sub.callState = CALL_STATE_UNINITIALIZED;
            sub.radioPowerState = RADIO_POWER_UNINITIALIZED;
            sub.nrMode = NR_MODE_UNKNOWN;
            sub.nrDualConnectivityEnabled = null;
            sub.userAllowedNetworkTypes = null;
            sub.dataAllowed = null;
            unregisterSubscriptionCallback(sub);
        }
    }

    private void handleActiveDataSubIdChanged(int callbackSubId) {
        retryFailedCallStateSubscriptions();
        mHasActiveDataSubIdCallback = SubscriptionManager.isValidSubscriptionId(callbackSubId);
        setActiveDataSubId(mHasActiveDataSubIdCallback
                ? callbackSubId : SubscriptionManager.getDefaultDataSubscriptionId());
    }

    private void refreshActiveDataSubIdFromFallback() {
        if (!mHasActiveDataSubIdCallback) {
            setActiveDataSubId(SubscriptionManager.getDefaultDataSubscriptionId());
        } else {
            reevaluate();
        }
    }

    private void setActiveDataSubId(int activeDataSubId) {
        if (activeDataSubId != mActiveDataSubId) {
            dlog("Active data subId changed from " + mActiveDataSubId + " to " + activeDataSubId);
            cancelPendingDisable(mActiveDataSubId);
            mActiveDataSubId = activeDataSubId;
        }
        reevaluate();
    }

    private int getActiveDataSubId() {
        if (SubscriptionManager.isValidSubscriptionId(mActiveDataSubId)) {
            return mActiveDataSubId;
        }
        return SubscriptionManager.getDefaultDataSubscriptionId();
    }

    private void migrateLegacySettingIfNeeded(int subId) {
        final ContentResolver resolver = mContext.getContentResolver();
        final String key = SMART_5G + subId;
        if (Settings.Global.getString(resolver, key) != null) {
            return;
        }
        final String legacyValue = Settings.System.getStringForUser(
                resolver, key, UserHandle.USER_SYSTEM);
        if ("0".equals(legacyValue) || "1".equals(legacyValue)) {
            Settings.Global.putString(resolver, key, legacyValue);
        }
    }

    private boolean isEnabled(int subId) {
        final SubscriptionState sub = mSubscriptions.get(subId);
        if (sub != null && sub.smart5gEnabled != null) {
            return sub.smart5gEnabled;
        }
        final boolean enabled =
                Settings.Global.getInt(mContext.getContentResolver(), SMART_5G + subId, 0) == 1;
        if (sub != null) {
            sub.smart5gEnabled = enabled;
        }
        return enabled;
    }

    private boolean isDataConnectionAllowed(int subId) {
        final SubscriptionState sub = mSubscriptions.get(subId);
        if (sub != null && sub.dataAllowed != null) {
            return sub.dataAllowed;
        }
        if (sub != null) {
            return refreshDataConnectionAllowed(sub);
        }
        try {
            return mTelephonyManager.createForSubscriptionId(subId).isDataConnectionAllowed();
        } catch (RuntimeException e) {
            Slog.w(TAG, "Unable to read data state for subId " + subId, e);
            return true;
        }
    }

    private boolean refreshDataConnectionAllowed(SubscriptionState sub) {
        try {
            final boolean allowed =
                    mTelephonyManager.createForSubscriptionId(sub.subId).isDataConnectionAllowed();
            sub.dataAllowed = allowed;
            return allowed;
        } catch (RuntimeException e) {
            Slog.w(TAG, "Unable to read data state for subId " + sub.subId, e);
            return sub.dataAllowed != null ? sub.dataAllowed : true;
        }
    }

    private void reevaluate() {
        if (!mIsRuntimeMonitoringActive) {
            return;
        }
        updateTrafficMonitoring();
        updateRadioPolicy();
        if (!shouldKeepRuntimeMonitorsActive()) {
            unregisterRuntimeMonitors();
        }
    }

    private void updateRadioPolicy() {
        if (hasUninitializedCallState() || mIsPostCallGuardActive) {
            dlog("Holding radio policy for call state");
            cancelAllPendingDisables();
            return;
        }

        final boolean allowPowerReasonFallback = canUsePowerReasonFallback();
        for (int i = 0; i < mSubscriptions.size(); i++) {
            final SubscriptionState sub = mSubscriptions.valueAt(i);
            if (shouldDisable5g(sub)) {
                scheduleDisable(sub);
            } else {
                cancelPendingDisable(sub);
                if (sub.appliedRestriction != RESTRICTION_NONE) {
                    set5gAllowed(sub, true, allowPowerReasonFallback);
                }
            }
        }
    }

    private boolean shouldDisable5g(SubscriptionState sub) {
        if (!isEnabled(sub.subId) || !hasNonNrAllowedByUser(sub)) {
            return false;
        }
        if (sub.nrMode == NR_MODE_SA) {
            return hasHardDisableReason(sub);
        }
        if (mIsThermalRestricted) {
            return true;
        }
        if (isNonDefaultDataSub(sub.subId)) {
            return true;
        }
        if (!isDataConnectionAllowed(sub.subId)) {
            return true;
        }
        if (mIsTetheringActive) {
            return false;
        }
        if (mIsPowerSaveMode) {
            return true;
        }
        if (!mIsInteractive || mIsDeviceIdleMode) {
            return true;
        }
        if (mDefaultNetworkState == DEFAULT_NETWORK_NON_CELLULAR) {
            return true;
        }
        if (mDefaultNetworkState == DEFAULT_NETWORK_CELLULAR) {
            return !mIsGameActive && !mIsHighTraffic;
        }
        return false;
    }

    private boolean hasHardDisableReason(SubscriptionState sub) {
        return mIsThermalRestricted || isNonDefaultDataSub(sub.subId) || mIsPowerSaveMode;
    }

    private boolean isNonDefaultDataSub(int subId) {
        final int defaultDataSubId = SubscriptionManager.getDefaultDataSubscriptionId();
        return SubscriptionManager.isValidSubscriptionId(defaultDataSubId)
                && subId != defaultDataSubId;
    }

    private boolean isServingCellEndcCapable(int subId) {
        final SubscriptionState sub = mSubscriptions.get(subId);
        return sub != null && sub.nrMode == NR_MODE_NSA;
    }

    private Long getUserAllowedNetworkTypes(TelephonyManager tm, SubscriptionState sub) {
        if (sub != null && sub.userAllowedNetworkTypes != null) {
            return sub.userAllowedNetworkTypes;
        }
        try {
            final long types = tm.getAllowedNetworkTypesForReason(ALLOWED_NETWORK_TYPES_REASON_USER);
            if (sub != null) {
                sub.userAllowedNetworkTypes = types;
            }
            return types;
        } catch (RuntimeException e) {
            Slog.w(TAG, "Unable to read user allowed network types for subId "
                    + (sub != null ? sub.subId : INVALID_SUBSCRIPTION_ID), e);
            return null;
        }
    }

    private boolean isNrAllowedByUser(int subId) {
        final SubscriptionState sub = mSubscriptions.get(subId);
        if (sub != null && sub.userAllowedNetworkTypes != null) {
            return (sub.userAllowedNetworkTypes & TelephonyManager.NETWORK_TYPE_BITMASK_NR) != 0;
        }
        try {
            final TelephonyManager tm = mTelephonyManager.createForSubscriptionId(subId);
            final Long types = getUserAllowedNetworkTypes(tm, sub);
            return types != null && (types & TelephonyManager.NETWORK_TYPE_BITMASK_NR) != 0;
        } catch (RuntimeException e) {
            Slog.w(TAG, "Unable to read user allowed network types for subId " + subId, e);
            return false;
        }
    }

    private boolean hasNonNrAllowedByUser(SubscriptionState sub) {
        if (sub.userAllowedNetworkTypes != null) {
            return (sub.userAllowedNetworkTypes & ~TelephonyManager.NETWORK_TYPE_BITMASK_NR) != 0;
        }
        try {
            final TelephonyManager tm = mTelephonyManager.createForSubscriptionId(sub.subId);
            return hasNonNrAllowedByUser(tm, sub);
        } catch (RuntimeException e) {
            Slog.w(TAG, "Unable to read user allowed network types for subId " + sub.subId, e);
            return false;
        }
    }

    private boolean hasNonNrAllowedByUser(TelephonyManager tm, SubscriptionState sub) {
        final Long types = getUserAllowedNetworkTypes(tm, sub);
        return types != null && (types & ~TelephonyManager.NETWORK_TYPE_BITMASK_NR) != 0;
    }

    private boolean hasUninitializedCallState() {
        for (int i = 0; i < mSubscriptions.size(); i++) {
            final SubscriptionState sub = mSubscriptions.valueAt(i);
            if (sub.callStateFailed) {
                continue;
            }
            if (sub.callback == null || sub.callState == CALL_STATE_UNINITIALIZED) {
                return true;
            }
        }
        return false;
    }

    private boolean canUsePowerReasonFallback() {
        if (hasActiveCall()) {
            return false;
        }
        for (int i = 0; i < mSubscriptions.size(); i++) {
            if (mSubscriptions.valueAt(i).callStateFailed) {
                return false;
            }
        }
        return true;
    }

    private boolean hasActiveCall() {
        for (int i = 0; i < mSubscriptions.size(); i++) {
            final SubscriptionState sub = mSubscriptions.valueAt(i);
            if (sub.callState != CALL_STATE_UNINITIALIZED
                    && sub.callState != TelephonyManager.CALL_STATE_IDLE) {
                return true;
            }
        }
        return false;
    }

    private void startPostCallGuard() {
        mHandler.removeCallbacks(mPostCallGuardRunnable);
        mIsPostCallGuardActive = true;
        cancelAllPendingDisables();
        mHandler.postDelayed(mPostCallGuardRunnable, POST_CALL_GUARD_MS);
        dlog("Post-call guard started");
    }

    private void cancelPostCallGuard() {
        mHandler.removeCallbacks(mPostCallGuardRunnable);
        mIsPostCallGuardActive = false;
    }

    private boolean isAlreadyRestricted(SubscriptionState sub) {
        if (sub.nrMode == NR_MODE_SA) {
            return sub.appliedRestriction == RESTRICTION_POWER;
        }
        if (sub.appliedRestriction == RESTRICTION_POWER) {
            if (hasHardDisableReason(sub) || !canUsePowerReasonFallback()) {
                return true;
            }
            return sub.nrDualConnectivityEnabled == null;
        }
        return sub.appliedRestriction == RESTRICTION_ENDC
                && Boolean.FALSE.equals(sub.nrDualConnectivityEnabled);
    }

    private void scheduleDisable(SubscriptionState sub) {
        if (sub.pendingDisableAlarm != null || isAlreadyRestricted(sub)) {
            return;
        }
        final long now = SystemClock.elapsedRealtime();
        long delayMs = DISABLE_DELAY_MS;
        if (sub.lastDisableElapsed >= 0) {
            final long elapsedSinceLastDisable = now - sub.lastDisableElapsed;
            if (elapsedSinceLastDisable < DISABLE_COOLDOWN_MS) {
                delayMs = Math.max(delayMs, DISABLE_COOLDOWN_MS - elapsedSinceLastDisable);
            }
        }
        final AlarmManager.OnAlarmListener listener = new AlarmManager.OnAlarmListener() {
            @Override
            public void onAlarm() {
                if (sub.pendingDisableAlarm != this) {
                    return;
                }
                sub.pendingDisableAlarm = null;
                if (mSubscriptions.get(sub.subId) != sub) {
                    return;
                }
                if (!hasUninitializedCallState() && !mIsPostCallGuardActive
                        && shouldDisable5g(sub)) {
                    set5gAllowed(sub, false, canUsePowerReasonFallback());
                }
            }
        };
        sub.pendingDisableAlarm = listener;
        if (mAlarmManager != null) {
            mAlarmManager.setExact(AlarmManager.ELAPSED_REALTIME_WAKEUP, now + delayMs,
                    TAG + ".disable." + sub.subId, listener, mHandler);
        } else {
            mHandler.postDelayed(listener::onAlarm, delayMs);
        }
        dlog("Scheduled 5G disable for subId " + sub.subId + " in " + delayMs + "ms");
    }

    private void cancelPendingDisable(int subId) {
        if (!SubscriptionManager.isValidSubscriptionId(subId)) {
            return;
        }
        final SubscriptionState sub = mSubscriptions.get(subId);
        if (sub != null) {
            cancelPendingDisable(sub);
        }
    }

    private void cancelPendingDisable(SubscriptionState sub) {
        if (sub.pendingDisableAlarm != null) {
            if (mAlarmManager != null) {
                mAlarmManager.cancel(sub.pendingDisableAlarm);
            }
            sub.pendingDisableAlarm = null;
            dlog("Cancelled 5G disable for subId " + sub.subId);
        }
    }

    private void cancelAllPendingDisables() {
        for (int i = 0; i < mSubscriptions.size(); i++) {
            cancelPendingDisable(mSubscriptions.valueAt(i));
        }
    }

    private void set5gAllowed(
            SubscriptionState sub, boolean allowed, boolean allowPowerReasonFallback) {
        try {
            final TelephonyManager tm = mTelephonyManager.createForSubscriptionId(sub.subId);
            final long supportedRaf = tm.getSupportedRadioAccessFamily();
            if (supportedRaf == TelephonyManager.NETWORK_TYPE_BITMASK_UNKNOWN) {
                return;
            }
            if ((supportedRaf & TelephonyManager.NETWORK_TYPE_BITMASK_NR) == 0) {
                if (sub.appliedRestriction == RESTRICTION_ENDC) {
                    sub.appliedRestriction = RESTRICTION_NONE;
                } else if (sub.appliedRestriction == RESTRICTION_POWER
                        && allowPowerReasonFallback) {
                    set5gAllowedForPowerReason(tm, sub.subId, true);
                    sub.appliedRestriction = RESTRICTION_NONE;
                }
                return;
            }
            if (allowed) {
                if (sub.appliedRestriction == RESTRICTION_POWER) {
                    if (allowPowerReasonFallback) {
                        set5gAllowedForPowerReason(tm, sub.subId, true);
                        sub.appliedRestriction = RESTRICTION_NONE;
                    }
                    return;
                }
                if (sub.appliedRestriction == RESTRICTION_ENDC) {
                    final int endcResult = setNrDualConnectivityState(tm, sub, true);
                    if (endcResult == ENDC_RESULT_SUCCESS
                            || endcResult == ENDC_RESULT_UNCHANGED
                            || endcResult == ENDC_RESULT_UNSUPPORTED) {
                        sub.appliedRestriction = RESTRICTION_NONE;
                    }
                }
                return;
            }
            if (sub.nrMode == NR_MODE_SA) {
                if (sub.appliedRestriction == RESTRICTION_ENDC) {
                    if (setNrDualConnectivityState(tm, sub, true) == ENDC_RESULT_TRANSIENT_ERROR) {
                        return;
                    }
                    sub.appliedRestriction = RESTRICTION_NONE;
                }
                if (sub.appliedRestriction != RESTRICTION_POWER && allowPowerReasonFallback
                        && hasNonNrAllowedByUser(tm, sub)
                        && set5gAllowedForPowerReason(tm, sub.subId, false)) {
                    sub.appliedRestriction = RESTRICTION_POWER;
                    sub.lastDisableElapsed = SystemClock.elapsedRealtime();
                }
                return;
            }
            if (sub.appliedRestriction == RESTRICTION_POWER) {
                if (hasHardDisableReason(sub) || !allowPowerReasonFallback) {
                    return;
                }
                set5gAllowedForPowerReason(tm, sub.subId, true);
                sub.appliedRestriction = RESTRICTION_NONE;
            }
            final int endcResult = setNrDualConnectivityState(tm, sub, false);
            if (endcResult == ENDC_RESULT_SUCCESS) {
                sub.appliedRestriction = RESTRICTION_ENDC;
                sub.lastDisableElapsed = SystemClock.elapsedRealtime();
                return;
            }
            if (endcResult == ENDC_RESULT_UNCHANGED || endcResult == ENDC_RESULT_TRANSIENT_ERROR) {
                return;
            }
            if (sub.appliedRestriction == RESTRICTION_ENDC) {
                sub.appliedRestriction = RESTRICTION_NONE;
            }
            if (allowPowerReasonFallback && hasNonNrAllowedByUser(tm, sub)
                    && set5gAllowedForPowerReason(tm, sub.subId, false)) {
                sub.appliedRestriction = RESTRICTION_POWER;
                sub.lastDisableElapsed = SystemClock.elapsedRealtime();
            }
        } catch (RuntimeException e) {
            Slog.w(TAG, "Unable to update 5G policy for subId " + sub.subId, e);
        }
    }

    private int setNrDualConnectivityState(
            TelephonyManager tm, SubscriptionState sub, boolean allowed) {
        if (sub.nrDualConnectivityEnabled != null && sub.nrDualConnectivityEnabled == allowed) {
            return ENDC_RESULT_UNCHANGED;
        }
        try {
            final int state = allowed
                    ? TelephonyManager.NR_DUAL_CONNECTIVITY_ENABLE
                    : TelephonyManager.NR_DUAL_CONNECTIVITY_DISABLE;
            final int result = tm.setNrDualConnectivityState(state);
            if (result == TelephonyManager.ENABLE_NR_DUAL_CONNECTIVITY_SUCCESS) {
                sub.nrDualConnectivityEnabled = allowed;
                dlog((allowed ? "Enabled" : "Disabled")
                        + " NR dual connectivity for subId " + sub.subId);
                return ENDC_RESULT_SUCCESS;
            }
            Slog.w(TAG, "Unable to update NR dual connectivity for subId " + sub.subId
                    + ", result=" + result);
            sub.nrDualConnectivityEnabled = null;
            if (result == TelephonyManager.ENABLE_NR_DUAL_CONNECTIVITY_NOT_SUPPORTED) {
                return ENDC_RESULT_UNSUPPORTED;
            }
            return ENDC_RESULT_TRANSIENT_ERROR;
        } catch (UnsupportedOperationException e) {
            Slog.w(TAG, "NR dual connectivity unsupported for subId " + sub.subId, e);
            sub.nrDualConnectivityEnabled = null;
            return ENDC_RESULT_UNSUPPORTED;
        } catch (RuntimeException e) {
            Slog.w(TAG, "Unable to update NR dual connectivity for subId " + sub.subId, e);
            sub.nrDualConnectivityEnabled = null;
            return ENDC_RESULT_TRANSIENT_ERROR;
        }
    }

    private void reconcileNrDualConnectivityState(TelephonyManager tm, SubscriptionState sub) {
        try {
            if (tm.isRadioInterfaceCapabilitySupported(
                    TelephonyManager.CAPABILITY_NR_DUAL_CONNECTIVITY_CONFIGURATION_AVAILABLE)) {
                sub.nrDualConnectivityEnabled = tm.isNrDualConnectivityEnabled();
            } else {
                sub.nrDualConnectivityEnabled = null;
            }
        } catch (RuntimeException e) {
            Slog.w(TAG, "Unable to query NR dual connectivity for subId " + sub.subId, e);
            sub.nrDualConnectivityEnabled = null;
        }
    }

    private boolean set5gAllowedForPowerReason(
            TelephonyManager tm, int subId, boolean allowed) {
        final long currentTypes = tm.getAllowedNetworkTypesForReason(
                ALLOWED_NETWORK_TYPES_REASON_POWER);
        final long updatedTypes = allowed
                ? currentTypes | TelephonyManager.NETWORK_TYPE_BITMASK_NR
                : currentTypes & ~TelephonyManager.NETWORK_TYPE_BITMASK_NR;
        if (updatedTypes == currentTypes) {
            return false;
        }
        tm.setAllowedNetworkTypesForReason(ALLOWED_NETWORK_TYPES_REASON_POWER, updatedTypes);
        dlog((allowed ? "Enabled" : "Disabled") + " 5G for subId " + subId);
        return true;
    }

    private void updateTrafficMonitoring() {
        if (shouldMonitorTraffic()) {
            if (!mIsTrafficMonitoring) {
                mIsTrafficMonitoring = true;
                mIsHighTraffic = true;
                mInterfaceByteBaselines.clear();
                seedInterfaceByteBaselines();
                mLastTrafficSampleElapsed = SystemClock.elapsedRealtime();
                mHandler.postDelayed(mTrafficPollRunnable, TRAFFIC_POLL_INTERVAL_MS);
            }
        } else {
            stopTrafficMonitoring();
        }
    }

    private void seedInterfaceByteBaselines() {
        for (String interfaceName : mCellularInterfaces) {
            try {
                final long rxBytes = TrafficStats.getRxBytes(interfaceName);
                final long txBytes = TrafficStats.getTxBytes(interfaceName);
                if (rxBytes >= 0 && txBytes >= 0) {
                    mInterfaceByteBaselines.put(interfaceName, rxBytes + txBytes);
                }
            } catch (RuntimeException e) {
                Slog.w(TAG, "Unable to read traffic stats for " + interfaceName, e);
            }
        }
    }

    private boolean shouldMonitorTraffic() {
        final int subId = getActiveDataSubId();
        return SubscriptionManager.isValidSubscriptionId(subId)
                && isEnabled(subId)
                && isDataConnectionAllowed(subId)
                && isServingCellEndcCapable(subId)
                && isNrAllowedByUser(subId)
                && !mIsPowerSaveMode
                && !mIsThermalRestricted
                && !mIsGameActive
                && !mIsTetheringActive
                && mDefaultNetworkState == DEFAULT_NETWORK_CELLULAR
                && !mCellularInterfaces.isEmpty()
                && mIsInteractive
                && !mIsDeviceIdleMode;
    }

    private void stopTrafficMonitoring() {
        if (!mIsTrafficMonitoring) {
            return;
        }
        mIsTrafficMonitoring = false;
        mHandler.removeCallbacks(mTrafficPollRunnable);
        mInterfaceByteBaselines.clear();
        mLastTrafficSampleElapsed = 0;
    }

    private final class ActiveDataSubscriptionCallback extends TelephonyCallback implements
            TelephonyCallback.ActiveDataSubscriptionIdListener {
        @Override
        public void onActiveDataSubscriptionIdChanged(int subId) {
            if (!mIsRuntimeMonitoringActive) {
                return;
            }
            handleActiveDataSubIdChanged(subId);
        }
    }

    private static final class SubscriptionState {
        final int subId;
        AlarmManager.OnAlarmListener pendingDisableAlarm;
        long lastDisableElapsed = -1;
        Boolean nrDualConnectivityEnabled;
        Long userAllowedNetworkTypes;
        Boolean smart5gEnabled;
        Boolean dataAllowed;
        SubscriptionCallback callback;
        Runnable callStateRetryRunnable;
        int callStateRetryCount;
        boolean callStateFailed;
        int callState = CALL_STATE_UNINITIALIZED;
        int radioPowerState = RADIO_POWER_UNINITIALIZED;
        int nrMode = NR_MODE_UNKNOWN;
        int appliedRestriction = RESTRICTION_NONE;

        SubscriptionState(int subId) {
            this.subId = subId;
        }
    }

    private final class SubscriptionCallback extends TelephonyCallback implements
            TelephonyCallback.CallStateListener, TelephonyCallback.DataEnabledListener,
            TelephonyCallback.ServiceStateListener,
            TelephonyCallback.AllowedNetworkTypesListener,
            TelephonyCallback.RadioPowerStateListener {
        private final SubscriptionState mSub;
        private final TelephonyManager mTelephonyManager;

        SubscriptionCallback(SubscriptionState sub, TelephonyManager telephonyManager) {
            mSub = sub;
            mTelephonyManager = telephonyManager;
        }

        @Override
        public void onCallStateChanged(int state) {
            if (mSub.callback != this) {
                return;
            }
            cancelCallStateRetry(mSub);
            mSub.callStateRetryCount = 0;
            mSub.callStateFailed = false;
            if (state == mSub.callState) {
                return;
            }
            final boolean wasActiveCall = hasActiveCall();
            mSub.callState = state;
            dlog("Call state changed for subId " + mSub.subId + ": " + state);
            final boolean isActiveCall = hasActiveCall();
            if (wasActiveCall && !isActiveCall) {
                startPostCallGuard();
            } else if (isActiveCall) {
                cancelPostCallGuard();
            }
            reevaluate();
        }

        @Override
        public void onDataEnabledChanged(boolean enabled, int reason) {
            if (mSub.callback != this) {
                return;
            }
            dlog("Data enabled changed for subId " + mSub.subId + ": " + enabled);
            refreshDataConnectionAllowed(mSub);
            reevaluate();
        }

        @Override
        public void onServiceStateChanged(ServiceState serviceState) {
            if (mSub.callback != this) {
                return;
            }
            final int nrMode = resolveNrMode(serviceState);
            if (nrMode == mSub.nrMode) {
                return;
            }
            mSub.nrMode = nrMode;
            dlog("NR mode changed for subId " + mSub.subId + ": " + nrMode);
            reevaluate();
        }

        @Override
        public void onAllowedNetworkTypesChanged(int reason, long allowedNetworkType) {
            if (mSub.callback != this || reason != ALLOWED_NETWORK_TYPES_REASON_USER) {
                return;
            }
            if (mSub.userAllowedNetworkTypes != null
                    && mSub.userAllowedNetworkTypes == allowedNetworkType) {
                return;
            }
            mSub.userAllowedNetworkTypes = allowedNetworkType;
            dlog("User allowed network types changed for subId " + mSub.subId
                    + ": " + allowedNetworkType);
            reevaluate();
        }

        @Override
        public void onRadioPowerStateChanged(int state) {
            if (mSub.callback != this || state == mSub.radioPowerState) {
                return;
            }
            mSub.radioPowerState = state;
            dlog("Radio power state changed for subId " + mSub.subId + ": " + state);
            if (state != TelephonyManager.RADIO_POWER_ON) {
                mSub.nrDualConnectivityEnabled = null;
                return;
            }
            reconcileNrDualConnectivityState(mTelephonyManager, mSub);
            reevaluate();
        }
    }

    private static int resolveNrMode(ServiceState serviceState) {
        if (serviceState == null) {
            return NR_MODE_UNKNOWN;
        }
        final NetworkRegistrationInfo regInfo = serviceState.getNetworkRegistrationInfo(
                NetworkRegistrationInfo.DOMAIN_PS, AccessNetworkConstants.TRANSPORT_TYPE_WWAN);
        if (regInfo == null || !regInfo.isRegistered()) {
            return NR_MODE_NONE;
        }
        if (regInfo.getAccessNetworkTechnology() == TelephonyManager.NETWORK_TYPE_NR) {
            return NR_MODE_SA;
        }
        final DataSpecificRegistrationInfo dsri = regInfo.getDataSpecificInfo();
        return (dsri != null && dsri.isEnDcAvailable) ? NR_MODE_NSA : NR_MODE_NONE;
    }

    private static void dlog(String msg) {
        if (DEBUG) Slog.d(TAG, msg);
    }
}
