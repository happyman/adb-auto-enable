package com.tpn.adbautoenable;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;
import android.os.SystemClock;
import android.util.Log;
import java.net.InetAddress;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;

/**
 * Android 11-13 (API 30-33) discovery. registerServiceInfoCallback / getHostAddresses /
 * NsdServiceInfo.getNetwork only exist on API 34+, so this path uses the older
 * resolveService API (one resolution at a time) and getHost().
 * Invoke only from a worker thread.
 */
final class AdbDiscoveryLegacy {
    private static final String TAG = "ADBAutoEnable";
    private static final String TYPE = "_adb-tls-connect._tcp";
    private static final Object DISCOVERY_LOCK = new Object();
    private static final long TOTAL_MS = 10000;
    private static final long GRACE_AFTER_FOUND_MS = 2000;

    private AdbDiscoveryLegacy() {}

    static AdbEndpoint discover(Context context) {
        synchronized (DISCOVERY_LOCK) {
            Session session = new Session(context);
            WifiManager.MulticastLock multicast = null;
            boolean requested = false;
            try {
                Log.i(TAG, "mDNS legacy (API<34): starting; type=" + TYPE);
                if (Thread.currentThread().isInterrupted()) return null;
                AdbPortDiagnostic.logTlsPort();
                session.manager = (NsdManager) context.getSystemService(Context.NSD_SERVICE);
                if (session.manager == null) {
                    Log.w(TAG, "mDNS legacy: NSD unavailable");
                    return null;
                }
                WifiManager wifi = (WifiManager) context.getApplicationContext()
                        .getSystemService(Context.WIFI_SERVICE);
                if (wifi != null) {
                    try {
                        multicast = wifi.createMulticastLock("adb-auto-enable-discovery");
                        multicast.setReferenceCounted(false);
                        multicast.acquire();
                    } catch (RuntimeException e) {
                        Log.w(TAG, "mDNS legacy: multicast lock unavailable; continuing", e);
                    }
                }
                session.manager.discoverServices(TYPE, NsdManager.PROTOCOL_DNS_SD, session);
                requested = true;
                session.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                Log.i(TAG, "mDNS legacy: interrupted");
            } catch (RuntimeException e) {
                Log.w(TAG, "mDNS legacy: discovery exception", e);
            } finally {
                if (requested && session.manager != null) {
                    try {
                        session.manager.stopServiceDiscovery(session);
                    } catch (RuntimeException e) {
                        Log.w(TAG, "mDNS legacy: stop failed", e);
                    }
                }
                if (multicast != null && multicast.isHeld()) {
                    try {
                        multicast.release();
                    } catch (RuntimeException ignored) {
                    }
                }
            }
            if (Thread.currentThread().isInterrupted()) return null;
            List<AdbEndpoint> candidates = session.candidates();
            EndpointSelector.Prober prober = new HostFallbackProbe(new TcpProbe(),
                    endpoint -> NetworkUtils.getAdbCandidateHosts(context, endpoint.host));
            AdbEndpoint chosen = EndpointSelector.select(candidates, prober);
            Log.i(TAG, "mDNS legacy: candidates=" + candidates + "; chosen=" + chosen);
            return chosen;
        }
    }

    private static final class Session implements NsdManager.DiscoveryListener {
        final Context context;
        final long started = SystemClock.elapsedRealtime();
        final Queue<NsdServiceInfo> queue = new ArrayDeque<>();
        final List<AdbEndpoint> endpoints = new ArrayList<>();
        NsdManager manager;
        boolean resolving;
        boolean failed;
        long firstEndpointAt = -1;

        Session(Context context) {
            this.context = context;
        }

        synchronized void await() throws InterruptedException {
            while (!failed) {
                long now = SystemClock.elapsedRealtime();
                if (now - started >= TOTAL_MS) break;
                if (firstEndpointAt > 0 && !resolving && queue.isEmpty()
                        && now - firstEndpointAt >= GRACE_AFTER_FOUND_MS) break;
                wait(100);
            }
        }

        synchronized List<AdbEndpoint> candidates() {
            return new ArrayList<>(endpoints);
        }

        // Must be called holding this session's lock. Pre-API-34 NSD allows only
        // one outstanding resolveService call, so resolutions are serialized.
        private void pumpLocked() {
            if (resolving || manager == null) return;
            NsdServiceInfo next = queue.poll();
            if (next == null) return;
            resolving = true;
            try {
                manager.resolveService(next, new NsdManager.ResolveListener() {
                    @Override
                    public void onResolveFailed(NsdServiceInfo info, int error) {
                        synchronized (Session.this) {
                            resolving = false;
                            Log.w(TAG, "mDNS legacy: resolve failed code=" + error
                                    + " service=" + info.getServiceName());
                            pumpLocked();
                            Session.this.notifyAll();
                        }
                    }

                    @Override
                    public void onServiceResolved(NsdServiceInfo info) {
                        synchronized (Session.this) {
                            resolving = false;
                            int port = info.getPort();
                            InetAddress address = info.getHost();
                            String host = address == null ? null : address.getHostAddress();
                            Log.i(TAG, "mDNS legacy: resolved " + info.getServiceName()
                                    + " host=" + host + " port=" + port);
                            if (host != null && port > 0 && port <= 65535) {
                                List<String> locals =
                                        NetworkUtils.getPhysicalAddresses(context);
                                if (LocalAdbAddresses.matches(host, locals)) {
                                    endpoints.add(new AdbEndpoint(host, port));
                                    if (firstEndpointAt < 0) {
                                        firstEndpointAt = SystemClock.elapsedRealtime();
                                    }
                                } else {
                                    Log.i(TAG, "mDNS legacy: rejected non-local host " + host
                                            + " locals=" + locals);
                                }
                            }
                            pumpLocked();
                            Session.this.notifyAll();
                        }
                    }
                });
            } catch (RuntimeException e) {
                resolving = false;
                Log.w(TAG, "mDNS legacy: resolveService threw", e);
                pumpLocked();
            }
        }

        @Override
        public synchronized void onServiceFound(NsdServiceInfo info) {
            Log.i(TAG, "mDNS legacy: found " + info.getServiceName());
            queue.add(info);
            pumpLocked();
            notifyAll();
        }

        @Override
        public synchronized void onServiceLost(NsdServiceInfo info) {
            Log.i(TAG, "mDNS legacy: lost " + info.getServiceName());
            notifyAll();
        }

        @Override
        public void onDiscoveryStarted(String type) {
            Log.i(TAG, "mDNS legacy: discovery started");
        }

        @Override
        public void onDiscoveryStopped(String type) {
            Log.i(TAG, "mDNS legacy: discovery stopped");
        }

        @Override
        public synchronized void onStartDiscoveryFailed(String type, int error) {
            failed = true;
            Log.w(TAG, "mDNS legacy: start failed code=" + error);
            notifyAll();
        }

        @Override
        public void onStopDiscoveryFailed(String type, int error) {
            Log.w(TAG, "mDNS legacy: stop failed code=" + error);
        }
    }
}
