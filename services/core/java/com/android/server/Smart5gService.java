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
import static android.provider.Settings.Global.SMART_5G;
import static android.telephony.SubscriptionManager.INVALID_SUBSCRIPTION_ID;
import static android.telephony.TelephonyManager.ACTION_DEFAULT_DATA_SUBSCRIPTION_CHANGED;
import static android.telephony.TelephonyManager.ALLOWED_NETWORK_TYPES_REASON_POWER;
import static android.telephony.TelephonyManager.ALLOWED_NETWORK_TYPES_REASON_USER;
import static android.telephony.TelephonyManager.NETWORK_TYPE_BITMASK_NR;
import static android.telephony.TelephonyManager.NETWORK_TYPE_BITMASK_UNKNOWN;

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
import android.media.AudioManager;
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
import android.util.Dumpable;
import android.util.IndentingPrintWriter;
import android.util.LocalLog;
import android.util.Slog;
import android.util.SparseArray;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Executor;

/* Not smart enough yet, but we're getting there */
public class Smart5gService extends SystemService implements Dumpable {

    private static final String TAG = "Smart5gService";
    private static final boolean DEBUG = Build.IS_DEBUGGABLE;

    private static final long DISABLE_DELAY_MS = 5_000L;
    private static final long DISABLE_COOLDOWN_MS = 60_000L;
    private static final long POST_CALL_GUARD_MS = 4_000L;
    private static final long TRAFFIC_POLL_INTERVAL_MS = 3_000L;
    private static final long DUMP_TIMEOUT_MS = 2_000L;
    private static final int LOCAL_LOG_LINES = 32;
    private static final long TRAFFIC_HIGH_BPS = 1224 * 1024L;
    private static final long TRAFFIC_LOW_BPS = 824 * 1024L;
    private static final int HIGH_TRAFFIC_SAMPLES_REQUIRED = 2;
    private static final long UNKNOWN_BITMASK = -1L;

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
    private static final int RESTRICTION_SA_POWER = 2;
    private static final int RESTRICTION_LEGACY_POWER = 3;
    private static final String[] NET_STATE_NAMES = {"none", "cellular", "non_cellular"};
    private static final String[] NR_MODE_NAMES = {"unknown", "none", "nsa", "sa"};
    private static final String[] RESTRICTION_NAMES = {"none", "endc", "sa_power", "legacy_power"};

    private static final int ENDC_SUCCESS = 0;
    private static final int ENDC_UNCHANGED = 1;
    private static final int ENDC_UNSUPPORTED = 2;
    private static final int ENDC_TRANSIENT_ERROR = 3;

    private enum FreezeReason {
        CALL_UNINITIALIZED("call_state_uninitialized"),
        CELLULAR_CALL("cellular_call"),
        POST_CALL_GUARD("post_call_guard"),
        CELLULAR_VOIP("cellular_voip"),
        POST_VOIP_GUARD("post_voip_guard");

        final String label;
        FreezeReason(String label) { this.label = label; }
    }

    private enum Reason {
        ALLOW_DISABLED(false, "smart_5g_off"),
        ALLOW_USER_MODE(false, "user_mode_ineligible"),
        DISABLE_THERMAL(true, "thermal_severe"),
        DISABLE_NON_DDS(true, "non_dds"),
        DISABLE_DATA_OFF(true, "data_disabled"),
        ALLOW_TETHERING(false, "cellular_tethering"),
        DISABLE_BATTERY_SAVER(true, "battery_saver"),
        DISABLE_SCREEN_OFF(true, "screen_off"),
        DISABLE_DOZE(true, "device_idle"),
        DISABLE_NON_CELLULAR(true, "non_cellular_default"),
        ALLOW_SA_ACTIVE(false, "sa_context_clear"),
        ALLOW_NO_DEFAULT_NET(false, "no_default_network"),
        ALLOW_GAME(false, "foreground_game"),
        ALLOW_HIGH_TRAFFIC(false, "high_traffic"),
        ALLOW_NOT_NR(false, "non_nr_cell"),
        DISABLE_LOW_TRAFFIC(true, "low_traffic");

        final boolean disable;
        final String label;
        Reason(boolean disable, String label) { this.disable = disable; this.label = label; }
    }

    private final Context mContext;
    private final ServiceThread mHandlerThread;
    private final Handler mHandler;
    private final Executor mHandlerExecutor;
    private final SparseArray<SubscriptionState> mSubscriptions = new SparseArray<>();
    private final Map<String, Long> mInterfaceByteBaselines = new HashMap<>();
    private final Map<String, Boolean> mGamePackageCache = new HashMap<>();
    private final Set<Integer> mForegroundGameUids = new HashSet<>();
    private final LocalLog mTransitionLog = new LocalLog(LOCAL_LOG_LINES);

    private TelephonyManager mTelephonyManager;
    private SubscriptionManager mSubManager;
    private ConnectivityManager mConnectivityManager;
    private TetheringManager mTetheringManager;
    private PowerManager mPowerManager;
    private AlarmManager mAlarmManager;
    private AudioManager mAudioManager;

    private boolean mIsInteractive;
    private boolean mIsDeviceIdleMode;
    private boolean mIsPowerSaveMode;
    private boolean mIsThermalRestricted;
    private boolean mHasTetheredInterfaces;
    private boolean mIsTetheringUpstreamCellular;
    private boolean mIsTetheringActive;
    private boolean mIsGameActive;
    private boolean mIsHighTraffic;
    private int mHighTrafficSamples;
    private boolean mIsTrafficMonitoring;
    private boolean mIsRuntimeMonitoringActive;
    private boolean mIsShuttingDown;
    private boolean mIsPostCallGuardActive;
    private boolean mIsVoipAudioActive;
    private boolean mIsPostVoipGuardActive;
    private FreezeReason mLastFreezeReason;
    private int mDefaultNetworkState = DEFAULT_NETWORK_NONE;
    private int mDefaultDataSubId = INVALID_SUBSCRIPTION_ID;
    private int mActiveDataSubId = INVALID_SUBSCRIPTION_ID;
    private Network mDefaultNetwork;
    private LinkProperties mDefaultLinkProperties;
    private List<String> mCellularInterfaces = List.of();
    private long mLastTrafficSampleElapsed;

    private final Runnable mPostCallGuardRunnable = () -> {
        mIsPostCallGuardActive = false;
        if (mIsRuntimeMonitoringActive) {
            dlog("Post-call guard ended");
            reevaluate();
        }
    };

    private final Runnable mPostVoipGuardRunnable = () -> {
        mIsPostVoipGuardActive = false;
        if (mIsRuntimeMonitoringActive) {
            dlog("Post-VoIP guard ended");
            reevaluate();
        }
    };

    private final AudioManager.OnModeChangedListener mAudioModeListener;

    private final PowerManager.OnThermalStatusChangedListener mThermalStatusListener = status -> {
        if (!mIsRuntimeMonitoringActive) return;
        final boolean restricted = status >= PowerManager.THERMAL_STATUS_SEVERE;
        if (restricted == mIsThermalRestricted) return;
        mIsThermalRestricted = restricted;
        dlog("Thermal restriction active: " + restricted);
        reevaluate();
    };

    private final ContentObserver mSmart5gSettingObserver;

    private final BroadcastReceiver mIntentReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (!mIsRuntimeMonitoringActive || intent.getAction() == null) return;
            final String action = intent.getAction();
            dlog("received intent: " + action);
            switch (action) {
                case Intent.ACTION_SCREEN_ON -> {
                    mIsInteractive = mPowerManager.isInteractive();
                    mIsHighTraffic = false;
                    mHighTrafficSamples = 0;
                    cancelAllPendingDisables();
                    reevaluate();
                }
                case Intent.ACTION_SCREEN_OFF -> {
                    mIsInteractive = mPowerManager.isInteractive();
                    mIsHighTraffic = false;
                    mHighTrafficSamples = 0;
                    reevaluate();
                }
                case PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED -> {
                    mIsDeviceIdleMode = mPowerManager.isDeviceIdleMode();
                    reevaluate();
                }
                case ACTION_POWER_SAVE_MODE_CHANGED -> {
                    mIsPowerSaveMode = mPowerManager.isPowerSaveMode();
                    reevaluate();
                }
                case ACTION_DEFAULT_DATA_SUBSCRIPTION_CHANGED -> refreshDefaultDataSubId();
                case Intent.ACTION_SHUTDOWN -> handleShutdown();
                default -> Slog.e(TAG, "Unhandled intent: " + action);
            }
        }
    };

    private final ConnectivityManager.NetworkCallback mDefaultNetworkCallback =
            new ConnectivityManager.NetworkCallback() {
        @Override
        public void onAvailable(Network network) {
            if (!mIsRuntimeMonitoringActive || network.equals(mDefaultNetwork)) return;
            mDefaultNetwork = network;
            mDefaultLinkProperties = null;
            mDefaultNetworkState = DEFAULT_NETWORK_NONE;
            setCellularInterfaces(List.of());
        }

        @Override
        public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
            if (!mIsRuntimeMonitoringActive || !network.equals(mDefaultNetwork) || caps == null) {
                return;
            }
            final int state = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                    ? DEFAULT_NETWORK_CELLULAR : DEFAULT_NETWORK_NON_CELLULAR;
            final boolean ifacesChanged = state != DEFAULT_NETWORK_CELLULAR
                    ? setCellularInterfaces(List.of())
                    : (mDefaultLinkProperties != null
                            && setCellularInterfaces(mDefaultLinkProperties.getAllInterfaceNames()));
            if (state == mDefaultNetworkState) {
                if (ifacesChanged) reevaluate();
                return;
            }
            mDefaultNetworkState = state;
            dlog("Default network is "
                    + (state == DEFAULT_NETWORK_CELLULAR ? "cellular" : "non-cellular"));
            reevaluate();
        }

        @Override
        public void onLinkPropertiesChanged(Network network, LinkProperties lp) {
            if (!mIsRuntimeMonitoringActive || !network.equals(mDefaultNetwork)) return;
            mDefaultLinkProperties = lp;
            if (mDefaultNetworkState == DEFAULT_NETWORK_CELLULAR
                    && setCellularInterfaces(lp != null ? lp.getAllInterfaceNames() : List.of())) {
                reevaluate();
            }
        }

        @Override
        public void onLost(Network network) {
            if (!mIsRuntimeMonitoringActive || !network.equals(mDefaultNetwork)) return;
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
        public void onSubscriptionsChanged() { updateSubscriptions(); }
    };

    private final TelephonyCallback mActiveDataSubCallback = new ActiveDataSubCallback();

    private final UidObserver mUidObserver = new UidObserver() {
        @Override
        public void onUidStateChanged(int uid, int procState, long seq, int capability) {
            mHandler.post(() -> {
                if (!mIsRuntimeMonitoringActive) return;
                if (procState == ActivityManager.PROCESS_STATE_TOP && isGameUid(uid)) {
                    mForegroundGameUids.add(uid);
                } else {
                    mForegroundGameUids.remove(uid);
                }
                updateGameActiveState();
            });
        }

        @Override
        public void onUidGone(int uid, boolean disabled) {
            mHandler.post(() -> {
                if (!mIsRuntimeMonitoringActive) return;
                mForegroundGameUids.remove(uid);
                updateGameActiveState();
            });
        }
    };

    private final BroadcastReceiver mPackageReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (!mIsRuntimeMonitoringActive) return;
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

    private final TetheringManager.TetheringEventCallback mTetheringCallback =
            new TetheringManager.TetheringEventCallback() {
        @Override
        public void onTetheredInterfacesChanged(List<String> interfaces) {
            if (!mIsRuntimeMonitoringActive) return;
            mHasTetheredInterfaces = interfaces != null && !interfaces.isEmpty();
            updateTetheringActiveState();
        }

        @Override
        public void onUpstreamChanged(Network network) {
            if (!mIsRuntimeMonitoringActive) return;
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
            for (String iface : mCellularInterfaces) {
                final long rx;
                final long tx;
                try {
                    rx = TrafficStats.getRxBytes(iface);
                    tx = TrafficStats.getTxBytes(iface);
                } catch (RuntimeException e) {
                    Slog.w(TAG, "Unable to read traffic stats for " + iface, e);
                    mInterfaceByteBaselines.remove(iface);
                    continue;
                }
                if (rx < 0 || tx < 0) {
                    mInterfaceByteBaselines.remove(iface);
                    continue;
                }
                final long cur = rx + tx;
                final Long prev = mInterfaceByteBaselines.put(iface, cur);
                if (prev != null && cur >= prev) {
                    totalDelta += cur - prev;
                    hasValidDelta = true;
                }
            }
            if (hasValidDelta && timeDelta > 0) {
                final long bps = (long) (totalDelta * 1000.0 / timeDelta);
                final boolean wasHigh = mIsHighTraffic;
                if (bps >= TRAFFIC_HIGH_BPS) {
                    if (!mIsHighTraffic && ++mHighTrafficSamples >= HIGH_TRAFFIC_SAMPLES_REQUIRED) {
                        mIsHighTraffic = true;
                    }
                } else {
                    mHighTrafficSamples = 0;
                    if (bps <= TRAFFIC_LOW_BPS) mIsHighTraffic = false;
                }
                if (wasHigh != mIsHighTraffic) {
                    dlog("Mobile traffic rate=" + bps + " high=" + mIsHighTraffic);
                    reevaluate();
                }
            } else {
                mHighTrafficSamples = 0;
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
        mAudioModeListener = mode -> {
            if (!mIsRuntimeMonitoringActive) return;
            final boolean voip = isVoipAudioMode(mode);
            if (voip == mIsVoipAudioActive) return;
            mIsVoipAudioActive = voip;
            dlog("VoIP audio active: " + voip);
            mHandler.removeCallbacks(mPostVoipGuardRunnable);
            mIsPostVoipGuardActive = !voip;
            if (!voip) mHandler.postDelayed(mPostVoipGuardRunnable, POST_CALL_GUARD_MS);
            reevaluate();
        };
        mSmart5gSettingObserver = new ContentObserver(mHandler) {
            @Override
            public void onChange(boolean selfChange) {
                dlog("Smart5gSettingObserver: onChange");
                for (int i = 0; i < mSubscriptions.size(); i++) {
                    final SubscriptionState sub = mSubscriptions.valueAt(i);
                    final boolean wasEnabled = sub.smart5gEnabled;
                    sub.smart5gEnabled = readSmart5gSetting(sub.subId);
                    if (!wasEnabled && sub.smart5gEnabled && mIsRuntimeMonitoringActive) {
                        reconcilePowerRestrictionIfManaged(sub);
                    }
                }
                updateRuntimeMonitoringState();
            }
        };
    }

    @Override
    public String getDumpableName() { return TAG; }

    @Override
    public void dump(PrintWriter pw, String[] args) {
        final StringWriter sw = new StringWriter();
        final IndentingPrintWriter ipw = new IndentingPrintWriter(sw, "  ");
        if (mHandler.runWithScissors(() -> { dumpOnHandler(ipw); ipw.flush(); }, DUMP_TIMEOUT_MS)) {
            pw.print(sw);
        } else {
            pw.println("Timed out waiting for Smart5gService handler");
        }
        pw.flush();
    }

    private void dumpOnHandler(IndentingPrintWriter ipw) {
        final long now = SystemClock.elapsedRealtime();
        final FreezeReason freeze = evaluateFreezeReason();
        ipw.println("Smart5gService:");
        ipw.increaseIndent();
        ipw.println("monitoring=" + mIsRuntimeMonitoringActive
                + " freeze=" + (freeze != null ? freeze.label : "none")
                + " interactive=" + mIsInteractive + " doze=" + mIsDeviceIdleMode
                + " powerSave=" + mIsPowerSaveMode + " thermal=" + mIsThermalRestricted);
        ipw.println("defaultNet=" + NET_STATE_NAMES[mDefaultNetworkState]
                + " cellularIfaces=" + mCellularInterfaces + " tethering=" + mIsTetheringActive
                + " game=" + mIsGameActive + " postCallGuard=" + mIsPostCallGuardActive
                + " voip=" + mIsVoipAudioActive + " postVoipGuard=" + mIsPostVoipGuardActive);
        ipw.println("trafficMonitoring=" + mIsTrafficMonitoring
                + " highTraffic=" + mIsHighTraffic + " highSamples=" + mHighTrafficSamples
                + " dds=" + mDefaultDataSubId + " activeDataSub=" + getActiveDataSubId());
        for (int i = 0; i < mSubscriptions.size(); i++) {
            final SubscriptionState s = mSubscriptions.valueAt(i);
            final long pendingMs = s.pendingDisableAlarm != null
                    ? Math.max(0L, s.pendingDisableTargetElapsed - now) : -1L;
            final long cooldownMs = s.lastDisableElapsed >= 0
                    ? Math.max(0L, DISABLE_COOLDOWN_MS - (now - s.lastDisableElapsed)) : 0L;
            ipw.println("subId=" + s.subId + " enabled=" + s.smart5gEnabled
                    + " data=" + s.dataEnabled + " nrMode=" + NR_MODE_NAMES[s.nrMode]
                    + " restriction=" + RESTRICTION_NAMES[s.appliedRestriction]
                    + " reason=" + (s.lastReason != null ? s.lastReason.label : "none")
                    + " endc=" + s.endcEnabled + " endcUnsupported=" + s.endcUnsupported
                    + " call=" + s.callState + " radio=" + s.radioPowerState
                    + " pendingMs=" + pendingMs + " cooldownMs=" + cooldownMs);
        }
        ipw.println("Transitions:");
        ipw.increaseIndent();
        mTransitionLog.dump(ipw);
        ipw.decreaseIndent();
        ipw.decreaseIndent();
    }

    private void logTransition(String msg) {
        mTransitionLog.log(msg);
        dlog(msg);
    }

    @Override
    public void onStart() { Slog.v(TAG, "Starting Smart5gService"); }

    @Override
    public void onBootPhase(int phase) {
        if (phase == SystemService.PHASE_SYSTEM_SERVICES_READY) {
            mHandler.post(() -> {
                mTelephonyManager = mContext.getSystemService(TelephonyManager.class);
                mSubManager = mContext.getSystemService(SubscriptionManager.class);
                mConnectivityManager = mContext.getSystemService(ConnectivityManager.class);
                mTetheringManager = mContext.getSystemService(TetheringManager.class);
                mPowerManager = mContext.getSystemService(PowerManager.class);
                mAlarmManager = mContext.getSystemService(AlarmManager.class);
                mAudioManager = mContext.getSystemService(AudioManager.class);
            });
        } else if (phase == SystemService.PHASE_BOOT_COMPLETED) {
            mHandler.post(() -> {
                dlog("onBootPhase PHASE_BOOT_COMPLETED");
                mSubManager.addOnSubscriptionsChangedListener(mHandlerExecutor, mSubListener);
                updateSubscriptions();
            });
        }
    }

    private boolean readSmart5gSetting(int subId) {
        return Settings.Global.getInt(mContext.getContentResolver(), SMART_5G + subId, 0) == 1;
    }

    private boolean shouldKeepRuntimeMonitorsActive() {
        for (int i = 0; i < mSubscriptions.size(); i++) {
            final SubscriptionState sub = mSubscriptions.valueAt(i);
            if (sub.smart5gEnabled || sub.appliedRestriction != RESTRICTION_NONE) return true;
        }
        return false;
    }

    private void updateRuntimeMonitoringState() {
        if (shouldKeepRuntimeMonitorsActive()) {
            if (!mIsRuntimeMonitoringActive) {
                registerRuntimeMonitors();
            } else {
                ensureSubscriptionCallbacksRegistered();
            }
            reevaluate();
        } else {
            unregisterRuntimeMonitors();
        }
    }

    private void ensureSubscriptionCallbacksRegistered() {
        for (int i = 0; i < mSubscriptions.size(); i++) {
            final SubscriptionState sub = mSubscriptions.valueAt(i);
            if (sub.callback == null) registerSubscriptionCallback(sub);
        }
    }

    private void safeRun(String label, Runnable action) {
        try {
            action.run();
        } catch (RuntimeException e) {
            Slog.w(TAG, "Unable to " + label, e);
        }
    }

    private void registerRuntimeMonitors() {
        if (mIsRuntimeMonitoringActive) return;
        logTransition("Registering runtime monitors");
        mIsRuntimeMonitoringActive = true;
        mIsInteractive = mPowerManager.isInteractive();
        mIsDeviceIdleMode = mPowerManager.isDeviceIdleMode();
        mIsPowerSaveMode = mPowerManager.isPowerSaveMode();
        mDefaultDataSubId = SubscriptionManager.getDefaultDataSubscriptionId();
        mActiveDataSubId = INVALID_SUBSCRIPTION_ID;
        mIsHighTraffic = false;
        mHighTrafficSamples = 0;

        final IntentFilter filter = new IntentFilter(ACTION_POWER_SAVE_MODE_CHANGED);
        filter.addAction(Intent.ACTION_SCREEN_ON);
        filter.addAction(Intent.ACTION_SCREEN_OFF);
        filter.addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED);
        filter.addAction(ACTION_DEFAULT_DATA_SUBSCRIPTION_CHANGED);
        filter.addAction(Intent.ACTION_SHUTDOWN);
        mContext.registerReceiver(mIntentReceiver, filter, null, mHandler);

        safeRun("monitor default network", () ->
                mConnectivityManager.registerSystemDefaultNetworkCallback(
                        mDefaultNetworkCallback, mHandler));
        safeRun("monitor thermal status", () -> {
            mIsThermalRestricted = mPowerManager.getCurrentThermalStatus()
                    >= PowerManager.THERMAL_STATUS_SEVERE;
            mPowerManager.addThermalStatusListener(mHandlerExecutor, mThermalStatusListener);
        });
        safeRun("monitor active data subscription", () ->
                mTelephonyManager.registerTelephonyCallback(
                        mHandlerExecutor, mActiveDataSubCallback));
        if (mTetheringManager != null) {
            safeRun("monitor tethering", () ->
                    mTetheringManager.registerTetheringEventCallback(
                            mHandlerExecutor, mTetheringCallback));
        }
        if (mAudioManager != null) {
            safeRun("monitor audio mode", () -> {
                mAudioManager.addOnModeChangedListener(mHandlerExecutor, mAudioModeListener);
                mIsVoipAudioActive = isVoipAudioMode(mAudioManager.getMode());
            });
        }
        try {
            ActivityManager.getService().registerUidObserver(mUidObserver,
                    ActivityManager.UID_OBSERVER_PROCSTATE | ActivityManager.UID_OBSERVER_GONE,
                    ActivityManager.PROCESS_STATE_TOP, null);
            final List<ActivityManager.RunningAppProcessInfo> procs =
                    ActivityManager.getService().getRunningAppProcesses();
            if (procs != null) {
                for (ActivityManager.RunningAppProcessInfo p : procs) {
                    if (p.processState == ActivityManager.PROCESS_STATE_TOP && isGameUid(p.uid)) {
                        mForegroundGameUids.add(p.uid);
                    }
                }
                mIsGameActive = !mForegroundGameUids.isEmpty();
            }
        } catch (RemoteException | RuntimeException e) {
            Slog.w(TAG, "Unable to monitor foreground games", e);
        }

        final IntentFilter pkgFilter = new IntentFilter();
        pkgFilter.addAction(Intent.ACTION_PACKAGE_ADDED);
        pkgFilter.addAction(Intent.ACTION_PACKAGE_CHANGED);
        pkgFilter.addAction(Intent.ACTION_PACKAGE_REMOVED);
        pkgFilter.addAction(Intent.ACTION_PACKAGE_REPLACED);
        pkgFilter.addDataScheme("package");
        mContext.registerReceiverForAllUsers(mPackageReceiver, pkgFilter, null, mHandler);

        for (int i = 0; i < mSubscriptions.size(); i++) {
            registerSubscriptionCallback(mSubscriptions.valueAt(i));
        }
    }

    private void unregisterRuntimeMonitors() {
        if (!mIsRuntimeMonitoringActive) return;
        logTransition("Unregistering runtime monitors");
        mIsRuntimeMonitoringActive = false;
        mLastFreezeReason = null;
        mHandler.removeCallbacks(mPostCallGuardRunnable);
        mHandler.removeCallbacks(mPostVoipGuardRunnable);
        mIsPostCallGuardActive = false;
        mIsPostVoipGuardActive = false;
        mIsVoipAudioActive = false;
        cancelAllPendingDisables();
        stopTrafficMonitoring();
        unregisterSubscriptionCallbacks();

        safeRun("unregister package receiver", () -> mContext.unregisterReceiver(mPackageReceiver));
        safeRun("unregister uid observer", () -> {
            try {
                ActivityManager.getService().unregisterUidObserver(mUidObserver);
            } catch (RemoteException e) {
                Slog.w(TAG, "Unable to unregister uid observer", e);
            }
        });
        if (mAudioManager != null) {
            safeRun("unregister audio mode listener", () ->
                    mAudioManager.removeOnModeChangedListener(mAudioModeListener));
        }
        if (mTetheringManager != null) {
            safeRun("unregister tethering callback", () ->
                    mTetheringManager.unregisterTetheringEventCallback(mTetheringCallback));
        }
        safeRun("unregister active data sub callback", () ->
                mTelephonyManager.unregisterTelephonyCallback(mActiveDataSubCallback));
        safeRun("unregister thermal listener", () ->
                mPowerManager.removeThermalStatusListener(mThermalStatusListener));
        safeRun("unregister default network callback", () ->
                mConnectivityManager.unregisterNetworkCallback(mDefaultNetworkCallback));
        safeRun("unregister intent receiver", () -> mContext.unregisterReceiver(mIntentReceiver));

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
        mDefaultDataSubId = INVALID_SUBSCRIPTION_ID;
        mActiveDataSubId = INVALID_SUBSCRIPTION_ID;
        mIsHighTraffic = false;
        mHighTrafficSamples = 0;
    }

    private boolean isGameUid(int uid) {
        final PackageManager pm = mContext.getPackageManager();
        final String[] packages = pm.getPackagesForUid(uid);
        if (packages == null) return false;
        for (String pkg : packages) {
            final Boolean cached = mGamePackageCache.get(pkg);
            if (cached != null) {
                if (cached) return true;
                continue;
            }
            try {
                final ApplicationInfo ai = pm.getApplicationInfoAsUser(
                        pkg, 0, UserHandle.getUserId(uid));
                final boolean isGame = ai.category == ApplicationInfo.CATEGORY_GAME
                        || (ai.flags & ApplicationInfo.FLAG_IS_GAME) != 0;
                mGamePackageCache.put(pkg, isGame);
                if (isGame) return true;
            } catch (PackageManager.NameNotFoundException e) {
                dlog("Unable to classify package " + pkg);
            }
        }
        return false;
    }

    private void updateGameActiveState() {
        final boolean active = !mForegroundGameUids.isEmpty();
        if (active == mIsGameActive) return;
        mIsGameActive = active;
        dlog("Foreground game active: " + active);
        reevaluate();
    }

    private void updateTetheringActiveState() {
        final boolean active = mHasTetheredInterfaces && mIsTetheringUpstreamCellular;
        if (active == mIsTetheringActive) return;
        mIsTetheringActive = active;
        dlog("Tethering active: " + active);
        if (active) cancelAllPendingDisables();
        reevaluate();
    }

    private boolean setCellularInterfaces(List<String> interfaceNames) {
        if (Objects.equals(interfaceNames, mCellularInterfaces)) return false;
        mCellularInterfaces = List.copyOf(interfaceNames);
        if (mCellularInterfaces.isEmpty()) {
            stopTrafficMonitoring();
            mIsHighTraffic = false;
            mHighTrafficSamples = 0;
        } else if (mIsTrafficMonitoring) {
            mInterfaceByteBaselines.keySet().retainAll(mCellularInterfaces);
            seedMissingInterfaceByteBaselines();
        }
        dlog("Cellular interfaces: " + mCellularInterfaces);
        return true;
    }

    private boolean hasSameActiveSubscriptions(int[] newSubIds) {
        if (newSubIds.length != mSubscriptions.size()) return false;
        for (int subId : newSubIds) {
            if (mSubscriptions.get(subId) == null) return false;
        }
        return true;
    }

    private void updateSubscriptions() {
        final int[] raw = mSubManager.getActiveSubscriptionIdList();
        final int[] newSubIds = raw != null ? raw : new int[0];
        if (hasSameActiveSubscriptions(newSubIds)) {
            if (mIsRuntimeMonitoringActive) {
                ensureSubscriptionCallbacksRegistered();
                refreshDefaultDataSubId();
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

        for (int subId : newSubIds) {
            final SubscriptionState oldSub = previous.get(subId);
            final SubscriptionState sub = new SubscriptionState(
                    subId, mTelephonyManager.createForSubscriptionId(subId));
            resolver.registerContentObserver(Settings.Global.getUriFor(SMART_5G + subId), false,
                    mSmart5gSettingObserver, UserHandle.USER_ALL);
            sub.smart5gEnabled = readSmart5gSetting(subId);
            if (oldSub != null) {
                sub.appliedRestriction = oldSub.appliedRestriction;
                sub.lastDisableElapsed = oldSub.lastDisableElapsed;
                sub.endcUnsupported = oldSub.endcUnsupported;
            }
            mSubscriptions.put(subId, sub);
        }

        if (shouldKeepRuntimeMonitorsActive()) {
            if (mIsRuntimeMonitoringActive) {
                mDefaultDataSubId = SubscriptionManager.getDefaultDataSubscriptionId();
                for (int i = 0; i < mSubscriptions.size(); i++) {
                    registerSubscriptionCallback(mSubscriptions.valueAt(i));
                }
            } else {
                registerRuntimeMonitors();
            }
            reevaluate();
        } else {
            unregisterRuntimeMonitors();
        }
    }

    private void registerSubscriptionCallback(SubscriptionState sub) {
        unregisterSubscriptionCallback(sub);
        sub.userAllowedNetworkTypes = UNKNOWN_BITMASK;
        safeRun("register telephony callback for subId " + sub.subId, () -> {
            final SubscriptionCallback cb = new SubscriptionCallback(sub);
            sub.tm.registerTelephonyCallback(mHandlerExecutor, cb);
            sub.callback = cb;
            safeRun("read user allowed network types for subId " + sub.subId, () ->
                    sub.userAllowedNetworkTypes = sub.tm.getAllowedNetworkTypesForReason(
                            ALLOWED_NETWORK_TYPES_REASON_USER));
            reconcilePowerRestrictionIfManaged(sub);
        });
    }

    private void unregisterSubscriptionCallback(SubscriptionState sub) {
        if (sub.callback == null) return;
        final SubscriptionCallback cb = sub.callback;
        sub.callback = null;
        safeRun("unregister telephony callback for subId " + sub.subId,
                () -> sub.tm.unregisterTelephonyCallback(cb));
    }

    private void unregisterSubscriptionCallbacks() {
        for (int i = 0; i < mSubscriptions.size(); i++) {
            final SubscriptionState sub = mSubscriptions.valueAt(i);
            sub.callState = CALL_STATE_UNINITIALIZED;
            sub.radioPowerState = RADIO_POWER_UNINITIALIZED;
            sub.nrMode = NR_MODE_UNKNOWN;
            sub.endcEnabled = null;
            sub.userAllowedNetworkTypes = UNKNOWN_BITMASK;
            sub.dataEnabled = true;
            unregisterSubscriptionCallback(sub);
        }
    }

    private void refreshDefaultDataSubId() {
        final int newDds = SubscriptionManager.getDefaultDataSubscriptionId();
        if (newDds == mDefaultDataSubId) return;
        dlog("Default data subId changed from " + mDefaultDataSubId + " to " + newDds);
        final SubscriptionState prevSub = mSubscriptions.get(mDefaultDataSubId);
        if (prevSub != null) cancelPendingDisable(prevSub);
        mDefaultDataSubId = newDds;
        reevaluate();
    }

    private int getActiveDataSubId() {
        return SubscriptionManager.isValidSubscriptionId(mActiveDataSubId)
                ? mActiveDataSubId : mDefaultDataSubId;
    }

    private void handleShutdown() {
        mIsShuttingDown = true;
        cancelAllPendingDisables();
        stopTrafficMonitoring();
        restorePowerRestrictionsForShutdown();
    }

    private void restorePowerRestrictionsForShutdown() {
        for (int i = 0; i < mSubscriptions.size(); i++) {
            final SubscriptionState sub = mSubscriptions.valueAt(i);
            if (sub.callback == null || sub.callState != TelephonyManager.CALL_STATE_IDLE) return;
        }
        for (int i = 0; i < mSubscriptions.size(); i++) {
            final SubscriptionState sub = mSubscriptions.valueAt(i);
            if (sub.appliedRestriction == RESTRICTION_SA_POWER
                    || sub.appliedRestriction == RESTRICTION_LEGACY_POWER) {
                actuateAllow(sub);
            }
        }
    }

    private void reconcilePowerRestrictionIfManaged(SubscriptionState sub) {
        if (!sub.smart5gEnabled || sub.appliedRestriction != RESTRICTION_NONE) return;
        if (sub.userAllowedNetworkTypes == UNKNOWN_BITMASK) {
            safeRun("read user allowed network types for subId " + sub.subId, () ->
                    sub.userAllowedNetworkTypes = sub.tm.getAllowedNetworkTypesForReason(
                            ALLOWED_NETWORK_TYPES_REASON_USER));
        }
        if (!sub.isUserNrEligible()) return;
        safeRun("reconcile power restriction for subId " + sub.subId, () -> {
            final long raf = sub.tm.getSupportedRadioAccessFamily();
            if (raf == NETWORK_TYPE_BITMASK_UNKNOWN || (raf & NETWORK_TYPE_BITMASK_NR) == 0) return;
            final long power = sub.tm.getAllowedNetworkTypesForReason(
                    ALLOWED_NETWORK_TYPES_REASON_POWER);
            if (power != NETWORK_TYPE_BITMASK_UNKNOWN && (power & NETWORK_TYPE_BITMASK_NR) == 0) {
                sub.appliedRestriction = sub.endcUnsupported
                        ? RESTRICTION_LEGACY_POWER : RESTRICTION_SA_POWER;
                logTransition("Adopted " + RESTRICTION_NAMES[sub.appliedRestriction]
                        + " for subId " + sub.subId);
            }
        });
    }

    private void reevaluate() {
        if (!mIsRuntimeMonitoringActive) return;
        updateTrafficMonitoring();
        updateRadioPolicy();
        if (!shouldKeepRuntimeMonitorsActive()) unregisterRuntimeMonitors();
    }

    private FreezeReason evaluateFreezeReason() {
        for (int i = 0; i < mSubscriptions.size(); i++) {
            final SubscriptionState sub = mSubscriptions.valueAt(i);
            if (sub.callback == null || sub.callState == CALL_STATE_UNINITIALIZED) {
                return FreezeReason.CALL_UNINITIALIZED;
            }
        }
        if (hasActiveCellularCall()) return FreezeReason.CELLULAR_CALL;
        if (mIsPostCallGuardActive) return FreezeReason.POST_CALL_GUARD;
        if ((mIsVoipAudioActive || mIsPostVoipGuardActive)
                && mDefaultNetworkState == DEFAULT_NETWORK_CELLULAR) {
            return mIsVoipAudioActive ? FreezeReason.CELLULAR_VOIP : FreezeReason.POST_VOIP_GUARD;
        }
        return null;
    }

    private static boolean isVoipAudioMode(int mode) {
        return mode == AudioManager.MODE_IN_COMMUNICATION
                || mode == AudioManager.MODE_COMMUNICATION_REDIRECT;
    }

    private boolean hasActiveCellularCall() {
        for (int i = 0; i < mSubscriptions.size(); i++) {
            final int cs = mSubscriptions.valueAt(i).callState;
            if (cs != CALL_STATE_UNINITIALIZED && cs != TelephonyManager.CALL_STATE_IDLE) {
                return true;
            }
        }
        return false;
    }

    private void updateRadioPolicy() {
        if (mIsShuttingDown) {
            cancelAllPendingDisables();
            restorePowerRestrictionsForShutdown();
            return;
        }
        final FreezeReason freeze = evaluateFreezeReason();
        if (freeze != mLastFreezeReason) {
            logTransition(freeze != null
                    ? "Freeze entered: " + freeze.label
                    : "Freeze exited: " + mLastFreezeReason.label);
            mLastFreezeReason = freeze;
        }
        if (freeze != null) {
            cancelAllPendingDisables();
            return;
        }
        for (int i = 0; i < mSubscriptions.size(); i++) {
            final SubscriptionState sub = mSubscriptions.valueAt(i);
            final Reason reason = evaluateSubReason(sub);
            if (!sub.smart5gEnabled && sub.appliedRestriction == RESTRICTION_NONE) {
                cancelPendingDisable(sub);
                continue;
            }
            if (reason.disable) {
                scheduleDisable(sub);
            } else {
                cancelPendingDisable(sub);
                if (sub.appliedRestriction != RESTRICTION_NONE) actuateAllow(sub);
            }
        }
    }

    private Reason evaluateSubReason(SubscriptionState sub) {
        final Reason r;
        if (!sub.smart5gEnabled) r = Reason.ALLOW_DISABLED;
        else if (!sub.isUserNrEligible()) r = Reason.ALLOW_USER_MODE;
        else if (mIsThermalRestricted) r = Reason.DISABLE_THERMAL;
        else if (SubscriptionManager.isValidSubscriptionId(mDefaultDataSubId)
                && sub.subId != mDefaultDataSubId) r = Reason.DISABLE_NON_DDS;
        else if (!sub.dataEnabled) r = Reason.DISABLE_DATA_OFF;
        else if (mIsTetheringActive) r = Reason.ALLOW_TETHERING;
        else if (mIsPowerSaveMode) r = Reason.DISABLE_BATTERY_SAVER;
        else if (!mIsInteractive) r = Reason.DISABLE_SCREEN_OFF;
        else if (mIsDeviceIdleMode) r = Reason.DISABLE_DOZE;
        else if (mDefaultNetworkState == DEFAULT_NETWORK_NON_CELLULAR) {
            r = Reason.DISABLE_NON_CELLULAR;
        } else if (sub.useSaPolicy()) r = Reason.ALLOW_SA_ACTIVE;
        else if (mDefaultNetworkState != DEFAULT_NETWORK_CELLULAR) r = Reason.ALLOW_NO_DEFAULT_NET;
        else if (mIsGameActive) r = Reason.ALLOW_GAME;
        else if (mIsHighTraffic) r = Reason.ALLOW_HIGH_TRAFFIC;
        else if (sub.nrMode == NR_MODE_NSA
                || sub.appliedRestriction == RESTRICTION_ENDC
                || sub.appliedRestriction == RESTRICTION_LEGACY_POWER) {
            r = Reason.DISABLE_LOW_TRAFFIC;
        } else r = Reason.ALLOW_NOT_NR;
        sub.lastReason = r;
        return r;
    }

    private boolean isAlreadyRestricted(SubscriptionState sub) {
        if (sub.useSaPolicy()) return sub.appliedRestriction == RESTRICTION_SA_POWER;
        return (sub.appliedRestriction == RESTRICTION_ENDC && Boolean.FALSE.equals(sub.endcEnabled))
                || sub.appliedRestriction == RESTRICTION_LEGACY_POWER;
    }

    private void scheduleDisable(SubscriptionState sub) {
        if (sub.pendingDisableAlarm != null || isAlreadyRestricted(sub)) return;
        final long now = SystemClock.elapsedRealtime();
        long delayMs = DISABLE_DELAY_MS;
        if (sub.lastDisableElapsed >= 0) {
            delayMs = Math.max(delayMs, DISABLE_COOLDOWN_MS - (now - sub.lastDisableElapsed));
        }
        final AlarmManager.OnAlarmListener listener = new AlarmManager.OnAlarmListener() {
            @Override
            public void onAlarm() {
                if (sub.pendingDisableAlarm != this) return;
                sub.pendingDisableAlarm = null;
                sub.pendingDisableTargetElapsed = -1;
                if (mSubscriptions.get(sub.subId) != sub) return;
                if (mIsShuttingDown || evaluateFreezeReason() != null) {
                    cancelAllPendingDisables();
                    return;
                }
                if (evaluateSubReason(sub).disable) actuateRestrict(sub);
            }
        };
        sub.pendingDisableAlarm = listener;
        sub.pendingDisableTargetElapsed = now + delayMs;
        if (mAlarmManager != null) {
            mAlarmManager.setExact(AlarmManager.ELAPSED_REALTIME_WAKEUP, now + delayMs,
                    TAG + ".disable." + sub.subId, listener, mHandler);
        } else {
            mHandler.postDelayed(listener::onAlarm, delayMs);
        }
        dlog("Scheduled 5G disable for subId " + sub.subId + " in " + delayMs + "ms");
    }

    private void cancelPendingDisable(SubscriptionState sub) {
        if (sub.pendingDisableAlarm == null) return;
        if (mAlarmManager != null) mAlarmManager.cancel(sub.pendingDisableAlarm);
        sub.pendingDisableAlarm = null;
        sub.pendingDisableTargetElapsed = -1;
        dlog("Cancelled 5G disable for subId " + sub.subId);
    }

    private void cancelAllPendingDisables() {
        for (int i = 0; i < mSubscriptions.size(); i++) {
            cancelPendingDisable(mSubscriptions.valueAt(i));
        }
    }

    private void actuateRestrict(SubscriptionState sub) {
        try {
            final long raf = sub.tm.getSupportedRadioAccessFamily();
            if (raf == NETWORK_TYPE_BITMASK_UNKNOWN) return;
            if ((raf & NETWORK_TYPE_BITMASK_NR) == 0) {
                if ((sub.appliedRestriction == RESTRICTION_SA_POWER
                        || sub.appliedRestriction == RESTRICTION_LEGACY_POWER)
                        && !set5gAllowedForPowerReason(sub, true)) {
                    return;
                }
                sub.appliedRestriction = RESTRICTION_NONE;
                return;
            }
            if (sub.useSaPolicy()) {
                if (sub.appliedRestriction == RESTRICTION_LEGACY_POWER) {
                    sub.appliedRestriction = RESTRICTION_SA_POWER;
                    return;
                }
                if (sub.appliedRestriction == RESTRICTION_ENDC) {
                    if (setNrDualConnectivityState(sub, true) == ENDC_TRANSIENT_ERROR) return;
                    sub.appliedRestriction = RESTRICTION_NONE;
                }
                if (sub.appliedRestriction != RESTRICTION_SA_POWER
                        && set5gAllowedForPowerReason(sub, false)) {
                    sub.appliedRestriction = RESTRICTION_SA_POWER;
                    sub.lastDisableElapsed = SystemClock.elapsedRealtime();
                    logSubTransition(sub, "Restricted", RESTRICTION_SA_POWER);
                }
                return;
            }
            if (!sub.endcUnsupported) {
                final int result = setNrDualConnectivityState(sub, false);
                if (result == ENDC_SUCCESS) {
                    sub.appliedRestriction = RESTRICTION_ENDC;
                    sub.lastDisableElapsed = SystemClock.elapsedRealtime();
                    logSubTransition(sub, "Restricted", RESTRICTION_ENDC);
                    return;
                }
                if (result == ENDC_UNCHANGED) {
                    sub.appliedRestriction = RESTRICTION_ENDC;
                    return;
                }
                if (result == ENDC_TRANSIENT_ERROR) return;
                sub.endcUnsupported = true;
            }
            if (sub.appliedRestriction == RESTRICTION_ENDC) {
                sub.appliedRestriction = RESTRICTION_NONE;
            }
            if (sub.appliedRestriction != RESTRICTION_LEGACY_POWER
                    && set5gAllowedForPowerReason(sub, false)) {
                sub.appliedRestriction = RESTRICTION_LEGACY_POWER;
                sub.lastDisableElapsed = SystemClock.elapsedRealtime();
                logSubTransition(sub, "Restricted", RESTRICTION_LEGACY_POWER);
            }
        } catch (RuntimeException e) {
            Slog.w(TAG, "Unable to restrict 5G for subId " + sub.subId, e);
        }
    }

    private void actuateAllow(SubscriptionState sub) {
        try {
            final int prev = sub.appliedRestriction;
            if (prev == RESTRICTION_SA_POWER || prev == RESTRICTION_LEGACY_POWER) {
                if (set5gAllowedForPowerReason(sub, true)) {
                    sub.appliedRestriction = RESTRICTION_NONE;
                    logSubTransition(sub, "Restored", prev);
                }
                return;
            }
            if (prev == RESTRICTION_ENDC) {
                final int result = setNrDualConnectivityState(sub, true);
                if (result == ENDC_SUCCESS || result == ENDC_UNCHANGED
                        || result == ENDC_UNSUPPORTED) {
                    sub.appliedRestriction = RESTRICTION_NONE;
                    logSubTransition(sub, "Restored", prev);
                }
            }
        } catch (RuntimeException e) {
            Slog.w(TAG, "Unable to restore 5G for subId " + sub.subId, e);
        }
    }

    private void logSubTransition(SubscriptionState sub, String action, int restriction) {
        logTransition(action + " subId=" + sub.subId + " via " + RESTRICTION_NAMES[restriction]
                + " (" + (sub.lastReason != null ? sub.lastReason.label : "none") + ")");
    }

    private int setNrDualConnectivityState(SubscriptionState sub, boolean allowed) {
        if (sub.endcEnabled != null && sub.endcEnabled == allowed) return ENDC_UNCHANGED;
        try {
            final int result = sub.tm.setNrDualConnectivityState(allowed
                    ? TelephonyManager.NR_DUAL_CONNECTIVITY_ENABLE
                    : TelephonyManager.NR_DUAL_CONNECTIVITY_DISABLE);
            if (result == TelephonyManager.ENABLE_NR_DUAL_CONNECTIVITY_SUCCESS) {
                sub.endcEnabled = allowed;
                dlog((allowed ? "Enabled" : "Disabled") + " EN-DC for subId " + sub.subId);
                return ENDC_SUCCESS;
            }
            Slog.w(TAG, "Unable to update EN-DC for subId " + sub.subId + ", result=" + result);
            sub.endcEnabled = null;
            return result == TelephonyManager.ENABLE_NR_DUAL_CONNECTIVITY_NOT_SUPPORTED
                    ? ENDC_UNSUPPORTED : ENDC_TRANSIENT_ERROR;
        } catch (UnsupportedOperationException e) {
            Slog.w(TAG, "EN-DC unsupported for subId " + sub.subId, e);
            sub.endcEnabled = null;
            return ENDC_UNSUPPORTED;
        } catch (RuntimeException e) {
            Slog.w(TAG, "Unable to update EN-DC for subId " + sub.subId, e);
            sub.endcEnabled = null;
            return ENDC_TRANSIENT_ERROR;
        }
    }

    private boolean set5gAllowedForPowerReason(SubscriptionState sub, boolean allowed) {
        final long cur = sub.tm.getAllowedNetworkTypesForReason(ALLOWED_NETWORK_TYPES_REASON_POWER);
        if (cur == NETWORK_TYPE_BITMASK_UNKNOWN) return false;
        final long next = allowed ? cur | NETWORK_TYPE_BITMASK_NR : cur & ~NETWORK_TYPE_BITMASK_NR;
        if (!allowed && next == NETWORK_TYPE_BITMASK_UNKNOWN) return false;
        if (next == cur) return allowed;
        sub.tm.setAllowedNetworkTypesForReason(ALLOWED_NETWORK_TYPES_REASON_POWER, next);
        dlog((allowed ? "Enabled" : "Disabled") + " 5G via REASON_POWER for subId " + sub.subId);
        return true;
    }

    private void updateTrafficMonitoring() {
        if (shouldMonitorTraffic()) {
            if (!mIsTrafficMonitoring) {
                mIsTrafficMonitoring = true;
                mInterfaceByteBaselines.clear();
                seedMissingInterfaceByteBaselines();
                mLastTrafficSampleElapsed = SystemClock.elapsedRealtime();
                mHandler.postDelayed(mTrafficPollRunnable, TRAFFIC_POLL_INTERVAL_MS);
            }
        } else {
            stopTrafficMonitoring();
        }
    }

    private void seedMissingInterfaceByteBaselines() {
        for (String iface : mCellularInterfaces) {
            if (mInterfaceByteBaselines.containsKey(iface)) continue;
            try {
                final long rx = TrafficStats.getRxBytes(iface);
                final long tx = TrafficStats.getTxBytes(iface);
                if (rx >= 0 && tx >= 0) mInterfaceByteBaselines.put(iface, rx + tx);
            } catch (RuntimeException e) {
                Slog.w(TAG, "Unable to read traffic stats for " + iface, e);
            }
        }
    }

    private boolean shouldMonitorTraffic() {
        if (mIsShuttingDown || evaluateFreezeReason() != null || !mIsInteractive
                || mIsDeviceIdleMode || mIsPowerSaveMode || mIsThermalRestricted || mIsGameActive
                || mIsTetheringActive || mDefaultNetworkState != DEFAULT_NETWORK_CELLULAR
                || mCellularInterfaces.isEmpty()) {
            return false;
        }
        final SubscriptionState sub = mSubscriptions.get(getActiveDataSubId());
        return sub != null && sub.smart5gEnabled && sub.dataEnabled && sub.isUserNrEligible()
                && !sub.useSaPolicy()
                && (sub.nrMode == NR_MODE_NSA
                        || sub.appliedRestriction == RESTRICTION_ENDC
                        || sub.appliedRestriction == RESTRICTION_LEGACY_POWER);
    }

    private void stopTrafficMonitoring() {
        if (!mIsTrafficMonitoring) return;
        mIsTrafficMonitoring = false;
        mHandler.removeCallbacks(mTrafficPollRunnable);
        mInterfaceByteBaselines.clear();
        mLastTrafficSampleElapsed = 0;
        mIsHighTraffic = false;
        mHighTrafficSamples = 0;
    }

    private final class ActiveDataSubCallback extends TelephonyCallback implements
            TelephonyCallback.ActiveDataSubscriptionIdListener {
        @Override
        public void onActiveDataSubscriptionIdChanged(int subId) {
            if (!mIsRuntimeMonitoringActive) return;
            final int prev = getActiveDataSubId();
            mActiveDataSubId = subId;
            final int cur = getActiveDataSubId();
            if (cur != prev) {
                dlog("Active data subId changed from " + prev + " to " + cur);
                final SubscriptionState prevSub = mSubscriptions.get(prev);
                if (prevSub != null) cancelPendingDisable(prevSub);
                reevaluate();
            }
        }
    }

    private static final class SubscriptionState {
        final int subId;
        final TelephonyManager tm;
        boolean smart5gEnabled;
        boolean dataEnabled = true;
        long userAllowedNetworkTypes = UNKNOWN_BITMASK;
        Boolean endcEnabled;
        boolean endcUnsupported;
        int callState = CALL_STATE_UNINITIALIZED;
        int radioPowerState = RADIO_POWER_UNINITIALIZED;
        int nrMode = NR_MODE_UNKNOWN;
        int appliedRestriction = RESTRICTION_NONE;
        Reason lastReason;
        SubscriptionCallback callback;
        AlarmManager.OnAlarmListener pendingDisableAlarm;
        long pendingDisableTargetElapsed = -1;
        long lastDisableElapsed = -1;

        SubscriptionState(int subId, TelephonyManager tm) {
            this.subId = subId;
            this.tm = tm;
        }

        boolean isUserNrEligible() {
            return userAllowedNetworkTypes != UNKNOWN_BITMASK
                    && (userAllowedNetworkTypes & NETWORK_TYPE_BITMASK_NR) != 0
                    && (userAllowedNetworkTypes & ~NETWORK_TYPE_BITMASK_NR) != 0;
        }

        boolean useSaPolicy() {
            return nrMode == NR_MODE_SA || appliedRestriction == RESTRICTION_SA_POWER;
        }
    }

    private final class SubscriptionCallback extends TelephonyCallback implements
            TelephonyCallback.CallStateListener, TelephonyCallback.DataEnabledListener,
            TelephonyCallback.ServiceStateListener,
            TelephonyCallback.AllowedNetworkTypesListener,
            TelephonyCallback.RadioPowerStateListener {
        private final SubscriptionState mSub;

        SubscriptionCallback(SubscriptionState sub) { mSub = sub; }

        @Override
        public void onCallStateChanged(int state) {
            if (mSub.callback != this || state == mSub.callState) return;
            final boolean wasActive = hasActiveCellularCall();
            mSub.callState = state;
            dlog("Call state changed for subId " + mSub.subId + ": " + state);
            final boolean isActive = hasActiveCellularCall();
            if (wasActive && !isActive) {
                mHandler.removeCallbacks(mPostCallGuardRunnable);
                mIsPostCallGuardActive = true;
                cancelAllPendingDisables();
                mHandler.postDelayed(mPostCallGuardRunnable, POST_CALL_GUARD_MS);
                dlog("Post-call guard started");
            } else if (isActive) {
                mHandler.removeCallbacks(mPostCallGuardRunnable);
                mIsPostCallGuardActive = false;
            }
            reevaluate();
        }

        @Override
        public void onDataEnabledChanged(boolean enabled, int reason) {
            if (mSub.callback != this || enabled == mSub.dataEnabled) return;
            mSub.dataEnabled = enabled;
            dlog("Data enabled changed for subId " + mSub.subId + ": " + enabled);
            reevaluate();
        }

        @Override
        public void onServiceStateChanged(ServiceState ss) {
            if (mSub.callback != this) return;
            final int nrMode = resolveNrMode(ss);
            if (nrMode == mSub.nrMode) return;
            mSub.nrMode = nrMode;
            dlog("NR mode changed for subId " + mSub.subId + ": " + nrMode);
            reevaluate();
        }

        @Override
        public void onAllowedNetworkTypesChanged(int reason, long allowedNetworkType) {
            if (mSub.callback != this || reason != ALLOWED_NETWORK_TYPES_REASON_USER
                    || mSub.userAllowedNetworkTypes == allowedNetworkType) {
                return;
            }
            mSub.userAllowedNetworkTypes = allowedNetworkType;
            dlog("User allowed network types changed for subId " + mSub.subId
                    + ": " + allowedNetworkType);
            reevaluate();
        }

        @Override
        public void onRadioPowerStateChanged(int state) {
            if (mSub.callback != this || state == mSub.radioPowerState) return;
            mSub.radioPowerState = state;
            dlog("Radio power state changed for subId " + mSub.subId + ": " + state);
            if (state != TelephonyManager.RADIO_POWER_ON) {
                mSub.endcEnabled = null;
                return;
            }
            mSub.endcEnabled = null;
            safeRun("query EN-DC for subId " + mSub.subId, () -> mSub.endcEnabled =
                    mSub.tm.isRadioInterfaceCapabilitySupported(
                            TelephonyManager.CAPABILITY_NR_DUAL_CONNECTIVITY_CONFIGURATION_AVAILABLE)
                            ? mSub.tm.isNrDualConnectivityEnabled() : null);
            reconcilePowerRestrictionIfManaged(mSub);
            reevaluate();
        }
    }

    private static int resolveNrMode(ServiceState ss) {
        if (ss == null) return NR_MODE_UNKNOWN;
        final NetworkRegistrationInfo reg = ss.getNetworkRegistrationInfo(
                NetworkRegistrationInfo.DOMAIN_PS, AccessNetworkConstants.TRANSPORT_TYPE_WWAN);
        if (reg == null || !reg.isRegistered()) return NR_MODE_NONE;
        if (reg.getAccessNetworkTechnology() == TelephonyManager.NETWORK_TYPE_NR) return NR_MODE_SA;
        final DataSpecificRegistrationInfo dsri = reg.getDataSpecificInfo();
        return (dsri != null && dsri.isEnDcAvailable) ? NR_MODE_NSA : NR_MODE_NONE;
    }

    private static void dlog(String msg) { if (DEBUG) Slog.d(TAG, msg); }
}
