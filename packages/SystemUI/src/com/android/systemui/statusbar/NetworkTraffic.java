/**
 * Copyright (C) 2019-2026 crDroid Android Project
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

package com.android.systemui.statusbar;

import static com.android.systemui.statusbar.StatusBarIconView.STATE_ICON;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Rect;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.TrafficStats;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.PowerManager;
import android.os.Process;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.ArrayMap;
import android.util.ArraySet;
import android.util.AttributeSet;
import android.view.View;
import android.view.ViewParent;

import com.android.settingslib.net.NetworkTrafficRenderer;
import com.android.systemui.Dependency;
import com.android.systemui.plugins.DarkIconDispatcher;
import com.android.systemui.plugins.DarkIconDispatcher.DarkReceiver;
import com.android.systemui.res.R;
import com.android.systemui.tuner.TunerService;

import java.util.ArrayList;

/**
 * Status bar network traffic indicator.
 *
 * @hide
 */
public class NetworkTraffic extends View implements DarkReceiver, StatusIconDisplayable {

    private static final int MODE_UPSTREAM_AND_DOWNSTREAM = NetworkTrafficRenderer.MODE_BOTH;
    private static final int MODE_UPSTREAM_ONLY = NetworkTrafficRenderer.MODE_UPSTREAM;
    private static final int MODE_DOWNSTREAM_ONLY = NetworkTrafficRenderer.MODE_DOWNSTREAM;

    /**
     * Status bar icons have some empty space inside their own box, the text has none. Without this
     * the neighbors would be closer to it than to each other. The compose icons are cropped and
     * get their spacing from the row instead.
     */
    private static final int ICON_INSET_DP = 2;

    /** Updates in a row that have to be narrower before the view shrinks, so it does not jump. */
    private static final int SHRINK_AFTER_UPDATES = 3;

    private final Monitor mMonitor;

    private String mSlot;
    private boolean mBlocked;
    private boolean mTintManagedExternally;
    private boolean mColorIsStatic;
    private boolean isUsingQs;
    private int mTint = Color.WHITE;

    private boolean mInCompose;
    private boolean mAttached;
    private boolean mListening;
    private int mVisibleState = STATE_ICON;
    private boolean mWantVisible;
    private boolean mShown;
    private float mContentWidth;
    private int mNarrowerUpdates;
    private int mLayoutGeneration = -1;

    public NetworkTraffic(Context context) {
        this(context, null);
    }

    public NetworkTraffic(Context context, AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public NetworkTraffic(Context context, AttributeSet attrs, int defStyle) {
        super(context, attrs, defStyle);
        mMonitor = Monitor.get(context);

        // Nothing to show until the monitor says otherwise.
        setVisibility(View.GONE);
    }

    public static NetworkTraffic fromContext(Context context, String slot) {
        return fromContext(context, slot, false);
    }

    public static NetworkTraffic fromContext(Context context, String slot, boolean blocked) {
        NetworkTraffic v = new NetworkTraffic(context);
        v.mSlot = slot;
        v.mBlocked = blocked;
        v.mTintManagedExternally = true;
        return v;
    }

    /** A view for the compose status icons. It hides itself, tint it with setStaticDrawableColor. */
    public static NetworkTraffic forCompose(Context context, String slot) {
        NetworkTraffic v = fromContext(context, slot);
        v.mInCompose = true;
        return v;
    }

    public void setSlot(String slot) {
        mSlot = slot;
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (mAttached) return;
        mAttached = true;
        if (!mTintManagedExternally) {
            Dependency.get(DarkIconDispatcher.class).addDarkReceiver(this);
        }
        if (!mBlocked) {
            mListening = true;
            mMonitor.addListener(this);
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        if (!mAttached) return;
        mAttached = false;
        if (mListening) {
            mListening = false;
            mMonitor.removeListener(this);
        }
        if (!mTintManagedExternally) {
            Dependency.get(DarkIconDispatcher.class).removeDarkReceiver(this);
        }
    }

    @Override
    protected void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        mMonitor.onConfigurationChanged(getResources().getDisplayMetrics().density);
        mLayoutGeneration = -1;
        if (mListening) {
            onTrafficStateChanged();
        }
    }

    private void onTrafficStateChanged() {
        final Monitor m = mMonitor;
        mWantVisible = m.mShow;
        if (mWantVisible) {
            final float width = m.mRenderer.measureWidth();
            if (mLayoutGeneration != m.mLayoutGeneration || width > mContentWidth) {
                setContentWidth(width);
            } else if (width < mContentWidth && ++mNarrowerUpdates >= SHRINK_AFTER_UPDATES) {
                setContentWidth(width);
            } else if (width == mContentWidth) {
                mNarrowerUpdates = 0;
            }
            mLayoutGeneration = m.mLayoutGeneration;
            setContentDescription(m.mRenderer.describe());
            invalidate();
        }
        updateVisibility();
    }

    private void setContentWidth(float width) {
        mContentWidth = width;
        mNarrowerUpdates = 0;
        requestLayout();
    }

    /** The same on both sides, so that the indicator is in the middle between its neighbors. */
    private float getSidePadding() {
        return (mMonitor.mPaddingDp + (mInCompose ? 0 : ICON_INSET_DP))
                * getResources().getDisplayMetrics().density;
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        final int width = (int) Math.ceil(mContentWidth + 2 * getSidePadding());
        final int height = getResources().getDimensionPixelSize(
                R.dimen.status_bar_icon_container_height);
        setMeasuredDimension(resolveSize(width, widthMeasureSpec),
                resolveSize(height, heightMeasureSpec));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        mMonitor.mRenderer.draw(canvas, 0, getWidth(), getHeight(), mTint);
    }

    private boolean canShowTraffic() {
        if (!mAttached || mBlocked || getWindowVisibility() != View.VISIBLE) return false;
        final ViewParent parent = getParent();
        return parent instanceof View && ((View) parent).isShown();
    }

    private void updateVisibility() {
        final int visibility;
        if (!mWantVisible) {
            visibility = View.GONE;
        } else if (mVisibleState == STATE_ICON) {
            visibility = View.VISIBLE;
        } else {
            visibility = View.INVISIBLE;
        }
        mShown = visibility == View.VISIBLE;
        if (getVisibility() != visibility) {
            setVisibility(visibility);
        }
    }

    public void setTextColor(int color) {
        if (color == mTint) return;
        mTint = color;
        invalidate();
    }

    public void setIsUsingQs(boolean value) {
        isUsingQs = value;
    }

    @Override
    public void onDarkChanged(ArrayList<Rect> areas, float darkIntensity, int tint) {
        if (mColorIsStatic || isUsingQs) return;
        final int newTint = DarkIconDispatcher.getTint(areas, this, tint);
        if (newTint != mTint) {
            setTextColor(newTint);
        }
    }

    @Override
    public void setStaticDrawableColor(int color) {
        mColorIsStatic = true;
        if (color != mTint) {
            setTextColor(color);
        }
    }

    @Override
    public void setDecorColor(int color) {
    }

    @Override
    public String getSlot() {
        return mSlot;
    }

    @Override
    public boolean isIconVisible() {
        return mWantVisible;
    }

    public boolean isIconBlocked() {
        return mBlocked;
    }

    @Override
    public int getVisibleState() {
        return mVisibleState;
    }

    @Override
    public void setVisibleState(int state, boolean animate) {
        if (state == mVisibleState) return;
        mVisibleState = state;
        updateVisibility();
    }

    @Override
    public String toString() {
        return "NetworkTraffic(slot=" + mSlot + " blocked=" + mBlocked + " want=" + mWantVisible
                + " visibleState=" + mVisibleState + " shown=" + mShown + ")";
    }

    /**
     * Process-wide traffic sampler shared by all {@link NetworkTraffic} views.
     * Everything is main-thread only unless marked "bg".
     */
    private static final class Monitor implements TunerService.Tunable {

        private static final String TAG = "NetworkTraffic";

        // This must match the interface prefix in Connectivity's clatd.c.
        private static final String CLAT_PREFIX = "v4-";

        private static final long KILO = 1000L;
        private static final long MEGA = KILO * KILO;
        private static final long GIGA = MEGA * KILO;

        private static final long MIN_SAMPLE_INTERVAL_MS = 500L;

        private static final String NETWORK_TRAFFIC_ENABLED =
                "system:" + Settings.System.NETWORK_TRAFFIC_ENABLED;
        private static final String NETWORK_TRAFFIC_MODE =
                "system:" + Settings.System.NETWORK_TRAFFIC_MODE;
        private static final String NETWORK_TRAFFIC_AUTOHIDE =
                "system:" + Settings.System.NETWORK_TRAFFIC_AUTOHIDE;
        private static final String NETWORK_TRAFFIC_AUTOHIDE_THRESHOLD =
                "system:" + Settings.System.NETWORK_TRAFFIC_AUTOHIDE_THRESHOLD;
        private static final String NETWORK_TRAFFIC_UNITS =
                "system:" + Settings.System.NETWORK_TRAFFIC_UNITS;
        private static final String NETWORK_TRAFFIC_REFRESH_INTERVAL =
                "system:" + Settings.System.NETWORK_TRAFFIC_REFRESH_INTERVAL;
        private static final String NETWORK_TRAFFIC_HIDEARROW =
                "system:" + Settings.System.NETWORK_TRAFFIC_HIDEARROW;
        private static final String NETWORK_TRAFFIC_STYLE =
                "system:" + Settings.System.NETWORK_TRAFFIC_STYLE;
        private static final String NETWORK_TRAFFIC_PADDING =
                "system:" + Settings.System.NETWORK_TRAFFIC_PADDING;

        private static Monitor sInstance;

        static Monitor get(Context context) {
            if (sInstance == null) {
                sInstance = new Monitor(context.getApplicationContext());
            }
            return sInstance;
        }

        private final Context mContext;
        private final ConnectivityManager mConnectivityManager;
        private final PowerManager mPowerManager;
        private final TunerService mTunerService;
        private final Handler mMainHandler = new Handler(Looper.getMainLooper());
        private final Handler mBgHandler;
        private final ArraySet<NetworkTraffic> mListeners = new ArraySet<>();
        private final Runnable mTick = this::onTick;

        private final NetworkRequest mRequest = new NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build();

        private final NetworkTrafficRenderer mRenderer;
        private int mStyle = NetworkTrafficRenderer.STYLE_DEFAULT;
        private int mPaddingDp;
        /** Goes up when a setting changes the size, so that the views do not wait to shrink. */
        private int mLayoutGeneration;

        private boolean mEnabled;
        private int mMode = MODE_UPSTREAM_AND_DOWNSTREAM;
        private boolean mAutoHide;
        private long mAutoHideThreshold;
        private int mUnits = 1;
        private long mRefreshIntervalMs = 2000L;
        private boolean mHideArrows;

        private boolean mTunablesRegistered;
        private boolean mRunning;
        private boolean mReceiverRegistered;
        private boolean mScreenOn = true;
        private boolean mHasInternet;
        private boolean mResetBaseline = true;
        private long mTxRate;
        private long mRxRate;
        private volatile TrafficCallback mTrafficCallback;
        private volatile DefaultCallback mDefaultCallback;

        private boolean mShow;
        private int mShownGeneration = -1;

        private final ArrayMap<Network, String> mBgIfaces = new ArrayMap<>();
        private final ArraySet<String> mBgIfaceNames = new ArraySet<>();
        private boolean mBgNetworksChanged = true;
        private long mBgLastTx;
        private long mBgLastRx;
        private long mBgLastTime;

        private final BroadcastReceiver mScreenReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                final boolean on = Intent.ACTION_SCREEN_ON.equals(intent.getAction());
                if (on == mScreenOn) return;
                mScreenOn = on;
                if (on) {
                    kickTick();
                } else {
                    mMainHandler.removeCallbacks(mTick);
                    mResetBaseline = true;
                }
            }
        };

        private Monitor(Context context) {
            mContext = context;
            mConnectivityManager = context.getSystemService(ConnectivityManager.class);
            mPowerManager = context.getSystemService(PowerManager.class);
            mTunerService = Dependency.get(TunerService.class);
            final HandlerThread thread =
                    new HandlerThread(TAG, Process.THREAD_PRIORITY_BACKGROUND);
            thread.start();
            mBgHandler = new Handler(thread.getLooper());
            mRenderer = new NetworkTrafficRenderer(
                    context.getResources().getDisplayMetrics().density, this::getUnit);
            updateFont();
        }

        private void updateFont() {
            mRenderer.setFontFamily(mContext.getString(
                    com.android.internal.R.string.config_bodyFontFamily));
        }

        private String getUnit(boolean bits, int prefix) {
            final int res = switch (prefix) {
                case 0 -> bits ? R.string.kilobitspersecond_short
                        : R.string.kilobytespersecond_short;
                case 1 -> bits ? R.string.megabitspersecond_short
                        : R.string.megabytespersecond_short;
                default -> bits ? R.string.gigabitspersecond_short
                        : R.string.gigabytespersecond_short;
            };
            return mContext.getString(res);
        }

        void addListener(NetworkTraffic view) {
            if (!mListeners.add(view)) return;
            if (!mTunablesRegistered) {
                mTunablesRegistered = true;
                // Fires onTuningChanged() synchronously for every key.
                mTunerService.addTunable(this,
                        NETWORK_TRAFFIC_ENABLED,
                        NETWORK_TRAFFIC_MODE,
                        NETWORK_TRAFFIC_AUTOHIDE,
                        NETWORK_TRAFFIC_AUTOHIDE_THRESHOLD,
                        NETWORK_TRAFFIC_UNITS,
                        NETWORK_TRAFFIC_REFRESH_INTERVAL,
                        NETWORK_TRAFFIC_HIDEARROW,
                        NETWORK_TRAFFIC_STYLE,
                        NETWORK_TRAFFIC_PADDING);
            }
            updateRunning();
            view.onTrafficStateChanged();
        }

        void removeListener(NetworkTraffic view) {
            if (!mListeners.remove(view)) return;
            if (mListeners.isEmpty() && mTunablesRegistered) {
                mTunablesRegistered = false;
                mTunerService.removeTunable(this);
            }
            updateRunning();
        }

        void onConfigurationChanged(float density) {
            mRenderer.onConfigurationChanged(density);
            updateFont();
            mLayoutGeneration++;
        }

        @Override
        public void onTuningChanged(String key, String newValue) {
            if (key == null) return;
            switch (key) {
                case NETWORK_TRAFFIC_ENABLED:
                    mEnabled = TunerService.parseIntegerSwitch(newValue, false);
                    updateRunning();
                    break;
                case NETWORK_TRAFFIC_MODE:
                    mMode = TunerService.parseInteger(newValue, MODE_UPSTREAM_AND_DOWNSTREAM);
                    break;
                case NETWORK_TRAFFIC_AUTOHIDE:
                    mAutoHide = TunerService.parseIntegerSwitch(newValue, false);
                    break;
                case NETWORK_TRAFFIC_AUTOHIDE_THRESHOLD:
                    // kB -> bytes
                    mAutoHideThreshold =
                            Math.max(0, TunerService.parseInteger(newValue, 0)) * KILO;
                    break;
                case NETWORK_TRAFFIC_UNITS:
                    mUnits = TunerService.parseInteger(newValue, 1);
                    break;
                case NETWORK_TRAFFIC_REFRESH_INTERVAL:
                    mRefreshIntervalMs =
                            Math.max(1, TunerService.parseInteger(newValue, 2)) * 1000L;
                    break;
                case NETWORK_TRAFFIC_HIDEARROW:
                    mHideArrows = TunerService.parseIntegerSwitch(newValue, false);
                    break;
                case NETWORK_TRAFFIC_STYLE:
                    mStyle = TunerService.parseInteger(newValue,
                            NetworkTrafficRenderer.STYLE_DEFAULT);
                    break;
                case NETWORK_TRAFFIC_PADDING:
                    mPaddingDp = Math.clamp(TunerService.parseInteger(newValue, 0), 0,
                            NetworkTrafficRenderer.MAX_PADDING_DP);
                    break;
                default:
                    return;
            }
            mRenderer.setStyle(mStyle);
            mRenderer.setMode(mMode);
            mRenderer.setBits(mUnits == 0);
            mRenderer.setHideArrows(mHideArrows);
            mLayoutGeneration++;
            updateDisplay();
        }

        private void updateRunning() {
            final boolean run = mEnabled && !mListeners.isEmpty();
            if (run == mRunning) return;
            if (run) {
                start();
            } else {
                stop();
            }
            updateDisplay();
        }

        private void start() {
            mRunning = true;
            mScreenOn = mPowerManager == null || mPowerManager.isInteractive();
            mHasInternet = false;
            mResetBaseline = true;

            final IntentFilter filter = new IntentFilter();
            filter.addAction(Intent.ACTION_SCREEN_ON);
            filter.addAction(Intent.ACTION_SCREEN_OFF);
            mContext.registerReceiver(mScreenReceiver, filter, null, mMainHandler,
                    Context.RECEIVER_NOT_EXPORTED);
            mReceiverRegistered = true;

            mBgHandler.post(() -> {
                mBgIfaces.clear();
                mBgNetworksChanged = true;
            });
            final TrafficCallback trafficCallback = new TrafficCallback();
            final DefaultCallback defaultCallback = new DefaultCallback();
            mTrafficCallback = trafficCallback;
            mDefaultCallback = defaultCallback;
            mConnectivityManager.registerNetworkCallback(mRequest, trafficCallback, mBgHandler);
            mConnectivityManager.registerDefaultNetworkCallback(defaultCallback, mBgHandler);
        }

        private void stop() {
            mRunning = false;
            mMainHandler.removeCallbacks(mTick);
            if (mReceiverRegistered) {
                mReceiverRegistered = false;
                mContext.unregisterReceiver(mScreenReceiver);
            }
            final TrafficCallback trafficCallback = mTrafficCallback;
            final DefaultCallback defaultCallback = mDefaultCallback;
            // Clearing these first makes any already-queued bg callbacks no-ops.
            mTrafficCallback = null;
            mDefaultCallback = null;
            unregister(trafficCallback);
            unregister(defaultCallback);
            mHasInternet = false;
            mTxRate = 0;
            mRxRate = 0;
            mResetBaseline = true;
        }

        private void unregister(ConnectivityManager.NetworkCallback callback) {
            if (callback == null) return;
            try {
                mConnectivityManager.unregisterNetworkCallback(callback);
            } catch (IllegalArgumentException e) {
                // Not registered
            }
        }

        private void kickTick() {
            mResetBaseline = true;
            mMainHandler.removeCallbacks(mTick);
            mMainHandler.post(mTick);
        }

        private void onTick() {
            mMainHandler.removeCallbacks(mTick);
            if (!mRunning || !mScreenOn || !mHasInternet) {
                // Restarted by screen-on / internet-regained, which also reset the baseline.
                mResetBaseline = true;
                return;
            }
            if (anyListenerCanShow()) {
                final boolean reset = mResetBaseline;
                mResetBaseline = false;
                mBgHandler.post(() -> sample(reset));
            } else {
                // Nothing on screen (immersive app, collapsed shade, ...): skip the binder
                // calls, keep a cheap tick to notice when a view becomes visible again.
                mResetBaseline = true;
            }
            mMainHandler.postDelayed(mTick, mRefreshIntervalMs);
        }

        private boolean anyListenerCanShow() {
            for (int i = mListeners.size() - 1; i >= 0; i--) {
                if (mListeners.valueAt(i).canShowTraffic()) return true;
            }
            return false;
        }

        private void sample(boolean resetBaseline) {
            if (mTrafficCallback == null) return; // stopped meanwhile

            final long now = SystemClock.elapsedRealtime();
            final boolean baselineValid =
                    !resetBaseline && !mBgNetworksChanged && mBgLastTime > 0;
            final long timeDelta = now - mBgLastTime;
            if (baselineValid && timeDelta < MIN_SAMPLE_INTERVAL_MS) {
                // Too close to the previous sample: keep the baseline, skip the IPC.
                return;
            }

            final ArraySet<String> names = mBgIfaceNames;
            names.clear();
            for (int i = 0, n = mBgIfaces.size(); i < n; i++) {
                final String iface = mBgIfaces.valueAt(i);
                if (TextUtils.isEmpty(iface)) continue;
                names.add(iface);
                // Clat's IPv4 interface for IPv6-only networks.
                names.add(CLAT_PREFIX + iface);
            }

            long txBytes = 0;
            long rxBytes = 0;
            for (int i = 0, n = names.size(); i < n; i++) {
                final String iface = names.valueAt(i);
                // Missing interfaces report UNSUPPORTED (-1), not 0.
                final long tx = TrafficStats.getTxBytes(iface);
                if (tx > 0) txBytes += tx;
                final long rx = TrafficStats.getRxBytes(iface);
                if (rx > 0) rxBytes += rx;
            }

            long txRate = 0;
            long rxRate = 0;
            if (baselineValid && timeDelta > 0) {
                final long txDelta = txBytes - mBgLastTx;
                final long rxDelta = rxBytes - mBgLastRx;
                if (txDelta >= 0 && rxDelta >= 0) {
                    txRate = txDelta * 1000L / timeDelta;
                    rxRate = rxDelta * 1000L / timeDelta;
                }
            }
            mBgNetworksChanged = false;
            mBgLastTx = txBytes;
            mBgLastRx = rxBytes;
            mBgLastTime = now;

            final long finalTx = txRate;
            final long finalRx = rxRate;
            mMainHandler.post(() -> onSample(finalTx, finalRx));
        }

        private void onSample(long txRate, long rxRate) {
            if (!mRunning) return;
            mTxRate = txRate;
            mRxRate = rxRate;
            updateDisplay();
        }

        private void onInternetChanged(boolean hasInternet) {
            if (!mRunning || hasInternet == mHasInternet) return;
            mHasInternet = hasInternet;
            if (hasInternet) {
                kickTick();
            } else {
                mMainHandler.removeCallbacks(mTick);
                mTxRate = 0;
                mRxRate = 0;
            }
            updateDisplay();
        }

        private void updateDisplay() {
            final boolean showUpstream =
                    mMode == MODE_UPSTREAM_ONLY || mMode == MODE_UPSTREAM_AND_DOWNSTREAM;
            final boolean showDownstream =
                    mMode == MODE_DOWNSTREAM_ONLY || mMode == MODE_UPSTREAM_AND_DOWNSTREAM;
            final long tx = mTxRate;
            final long rx = mRxRate;
            final boolean aboveThreshold = (showUpstream && tx > mAutoHideThreshold)
                    || (showDownstream && rx > mAutoHideThreshold);
            final boolean active = mRunning && mHasInternet && (!mAutoHide || aboveThreshold);

            final boolean changed = mRenderer.setSpeeds(tx, rx);
            if (active == mShow && !changed && mShownGeneration == mLayoutGeneration) return;
            mShow = active;
            mShownGeneration = mLayoutGeneration;
            for (int i = mListeners.size() - 1; i >= 0; i--) {
                mListeners.valueAt(i).onTrafficStateChanged();
            }
        }

        private final class TrafficCallback extends ConnectivityManager.NetworkCallback {
            // onAvailable() is always followed by onLinkPropertiesChanged(), no IPC needed.
            @Override
            public void onLinkPropertiesChanged(Network network, LinkProperties lp) {
                if (mTrafficCallback != this) return;
                final String iface = lp.getInterfaceName();
                final int index = mBgIfaces.indexOfKey(network);
                if (index >= 0 && TextUtils.equals(iface, mBgIfaces.valueAt(index))) return;
                mBgIfaces.put(network, iface);
                mBgNetworksChanged = true;
            }

            @Override
            public void onLost(Network network) {
                if (mTrafficCallback != this) return;
                final int index = mBgIfaces.indexOfKey(network);
                if (index < 0) return;
                mBgIfaces.removeAt(index);
                mBgNetworksChanged = true;
            }
        }

        private final class DefaultCallback extends ConnectivityManager.NetworkCallback {
            private int mLastReported = -1; // bg

            @Override
            public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
                // Fires on every signal strength change on cellular: dedupe before posting.
                report(caps != null
                        && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                        && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET));
            }

            @Override
            public void onLost(Network network) {
                report(false);
            }

            private void report(boolean hasInternet) {
                if (mDefaultCallback != this) return;
                final int value = hasInternet ? 1 : 0;
                if (value == mLastReported) return;
                mLastReported = value;
                mMainHandler.post(() -> {
                    if (mDefaultCallback == this) onInternetChanged(hasInternet);
                });
            }
        }
    }
}
