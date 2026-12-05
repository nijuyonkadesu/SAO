package one.njk.sao.floating.nativebridge;

import android.app.Activity;
import android.app.Instrumentation;
import android.view.inputmethod.InputMethodManager;
import android.content.ComponentName;
import android.content.BroadcastReceiver;
import android.content.IntentFilter;
import android.os.Build;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.widget.EditText;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import io.github.libxposed.api.XposedModule;

/** Modern libxposed API 102 entry; ordinary SAO never loads this class. */
public final class SaoXposedModule extends XposedModule {
    private Handler main;
    private final Set<Method> installed = new HashSet<>();
    private WeakReference<Activity> activity = new WeakReference<>(null);
    private ComposerPolicy policy;
    private NativeEditorSession editorSession;
    private volatile boolean resumed;
    private volatile boolean nativeActive;
    private long controlGeneration;
    private boolean controlRegistered;
    private boolean initialHandshake;
    private Context host;
    private volatile boolean bound;
    private volatile int moduleUid = -1;
    private final java.util.concurrent.Executor bridgeIo = java.util.concurrent.Executors.newSingleThreadExecutor(task -> {
        Thread worker = new Thread(task, "SAO bridge"); worker.setDaemon(true); return worker;
    });
    private final AtomicBoolean refreshQueued = new AtomicBoolean();
    private String modulePackage;
    private String processName;
    private boolean hooksInstalled;
    private INativeStickerClient.Stub client;
    private final Set<View> focusObserved = java.util.Collections.newSetFromMap(new java.util.WeakHashMap<>());
    private final Set<View> receiverObserved = java.util.Collections.newSetFromMap(new java.util.WeakHashMap<>());
    private volatile Bundle cachedState = Bundle.EMPTY;
    private volatile INativeStateObserver stateObserver;
    private final java.util.concurrent.atomic.AtomicReference<Bundle> pendingState = new java.util.concurrent.atomic.AtomicReference<>();
    private final AtomicBoolean notificationQueued = new AtomicBoolean();
    private volatile String hostVersion = "";
    private volatile String hostBuild = "";
    private String lastStatus = "";

    @Override public void onModuleLoaded(ModuleLoadedParam param) {
        processName = param.getProcessName();
        if (param.isSystemServer() || (!processName.equals("com.whatsapp") && !processName.equals("com.whatsapp.w4b") &&
            !processName.equals("com.instagram.android") && !processName.equals("com.discord"))) return;
        main = new Handler(Looper.getMainLooper());
        modulePackage = getModuleApplicationInfo().packageName;
        client = new HostClient();
    }
    @Override public void onPackageReady(PackageReadyParam param) {
        if (main == null || hooksInstalled || !param.getPackageName().equals(processName)) return;
        // Lifecycle diagnostics and the IPC connection must work even when a host version
        // has changed its composer classes. A failed adapter must not hide bridge activation.
        try {
            hook(Instrumentation.class.getDeclaredMethod("callActivityOnCreate", Activity.class, Bundle.class)).intercept(chain -> {
                Activity current = (Activity) chain.getArg(0);
                if (current.getPackageName().equals(processName)) {
                    activity = new WeakReference<>(current);
                    registerControl(current.getApplicationContext());
                    if (nativeActive) configureHost(current.getClassLoader());
                }
                return chain.proceed();
            });
            hook(Instrumentation.class.getDeclaredMethod("callActivityOnResume", Activity.class)).intercept(chain -> {
                Object result = chain.proceed();
                Activity current = (Activity) chain.getArg(0);
                if (current.getPackageName().equals(processName)) {
                    activity = new WeakReference<>(current); resumed = true;
                    registerControl(current.getApplicationContext());
                    if (!nativeActive) {
                        // One startup handshake discovers an already running floating service.
                        // No retries or editor/API work while inactive; signed start broadcasts
                        // wake this process if that initial bind was filtered or SAO was stopped.
                        if (!initialHandshake) { initialHandshake = true; connect(current.getApplicationContext()); }
                        return result;
                    }
                    configureHost(current.getClassLoader());
                    connect(current.getApplicationContext());
                    View decor = current.getWindow().getDecorView();
                    observeWindow(decor, current);
                    main.post(() -> { scan(current.getWindow().getDecorView(), current); publishState(); });
                    main.postDelayed(() -> { scan(current.getWindow().getDecorView(), current); publishState(); }, 300);
                }
                return result;
            });
            hook(Instrumentation.class.getDeclaredMethod("callActivityOnPause", Activity.class)).intercept(chain -> {
                Object result = chain.proceed();
                if (chain.getArg(0) == activity.get()) { resumed = false; if (nativeActive) publishState(); }
                return result;
            });
            hook(Instrumentation.class.getDeclaredMethod("callActivityOnDestroy", Activity.class)).intercept(chain -> {
                Object result = chain.proceed();
                if (chain.getArg(0) == activity.get()) {
                    if (editorSession != null) editorSession.clear();
                    activity.clear(); resumed = false; if (nativeActive) publishState();
                }
                return result;
            });
            hooksInstalled = true;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError error) { warn("Host lifecycle hooks unavailable: " + error.getClass().getSimpleName()); }
    }
    private void registerControl(Context context) {
        if (controlRegistered) return;
        host = context;
        BroadcastReceiver receiver = new BroadcastReceiver() {
            @Override public void onReceive(Context context, Intent intent) {
                applyActive(intent.getBooleanExtra("active", false), intent.getLongExtra("generation", 0));
            }
        };
        IntentFilter filter = new IntentFilter(modulePackage + ".floating.NATIVE_ACTIVE");
        String senderPermission = modulePackage + ".permission.NATIVE_CONTROL";
        if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(receiver, filter, senderPermission, main, Context.RECEIVER_EXPORTED);
        else context.registerReceiver(receiver, filter, senderPermission, main);
        BroadcastReceiver insert = new BroadcastReceiver() {
            @Override public void onReceive(Context context, Intent intent) {
                String token = intent.getStringExtra("token");
                Uri uri = intent.getParcelableExtra("uri");
                int result = !(client instanceof HostClient host) || token == null || uri == null ?
                    NativeInsertResult.REJECTED.wireValue :
                    host.performInsertBroadcast(uri, intent.getStringExtra("mime"),
                        intent.getLongExtra("requestId", 0));
                context.sendBroadcast(new Intent(NativeBridgeProtocol.INSERT_RESULT)
                    .putExtra("token", token).putExtra("result", result));
            }
        };
        try {
            IntentFilter insertFilter = new IntentFilter(NativeBridgeProtocol.INSERT);
            if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(insert, insertFilter, senderPermission, main, Context.RECEIVER_EXPORTED);
            else context.registerReceiver(insert, insertFilter, senderPermission, main);
        } catch (RuntimeException | LinkageError unsupported) {
            warn("Broadcast insert transport unavailable: " + unsupported.getClass().getSimpleName());
        }
        controlRegistered = true;
    }
    private void observeWindow(View decor, Activity current) {
        if (focusObserved.add(decor)) decor.getViewTreeObserver().addOnWindowFocusChangeListener(hasFocus -> {
            if (!nativeActive) return;
            if (hasFocus && resumed) scan(decor, current);
            publishState();
        });
    }
    private void applyActive(boolean active, long generation) {
        if (generation < controlGeneration || generation == controlGeneration && nativeActive == active) return;
        boolean newSession = generation > controlGeneration;
        controlGeneration = generation;
        if (!newSession && nativeActive == active) { if (!active) unbind(); return; }
        if (newSession && editorSession != null) editorSession.clear();
        if (newSession && policy != null) policy.reset();
        nativeActive = active;
        if (!active) {
            if (editorSession != null) editorSession.clear();
            cachedState = Bundle.EMPTY;
            unbind(); return;
        }
        Activity current = activity.get();
        if (host != null) connect(host);
        if (current != null && resumed) {
            configureHost(current.getClassLoader());
            View decor = current.getWindow().getDecorView();
            observeWindow(decor, current);
            scan(decor, current);
            // WA/Instagram may have created their IME while SAO was inactive. Reconnect
            // only on this activation, only the original focused supported text field.
            View focused = current.getCurrentFocus();
            if (focused instanceof EditText && policy != null && policy.isComposer((EditText) focused)) reconnectFocused((EditText) focused);
            publishState();
        }
    }
    private int configurationAttempts;
    private boolean adapterReady;
    private void configureHost(ClassLoader loader) {
        if (adapterReady || configurationAttempts++ >= 3) return;
        try {
            Class<?> composer;
            if (processName.equals("com.instagram.android")) {
                installGifDispatcher(loader);
                InstagramComposerPolicy instagram = new InstagramComposerPolicy(loader, bridgeIo);
                policy = instagram;
                if (one.njk.sao.BuildConfig.DEBUG) installGifDiagnostics(loader);
                editorSession = new NativeEditorSession(policy, modulePackage);
                composer = Class.forName("com.instagram.ui.widget.textview.ComposerAutoCompleteTextView", false, loader);
                for (Method method : composer.getMethods()) {
                    if (!method.getName().equals("setInputContentInfoListener") || method.getParameterCount() != 2 ||
                        method.getParameterTypes()[0] != String[].class || !installed.add(method)) continue;
                    hook(method).intercept(chain -> {
                        Object result = chain.proceed();
                        if (!nativeActive) return result;
                        EditText view = (EditText) chain.getThisObject();
                        if (editorSession.owns(view)) editorSession.clear();
                        instagram.configured(view, chain.getArg(1), method.getParameterTypes()[1]);
                        publishState();
                        if (chain.getArg(1) != null && instagram.isComposer(view)) {
                            observeReceiver(view);
                            if (view.isAttachedToWindow()) scanReceiverAfterLayout();
                            reconnectFocused(view);
                        }
                        return result;
                    });
                }
            } else if (processName.equals("com.discord")) {
                DiscordComposerPolicy discord = new DiscordComposerPolicy(loader, bridgeIo);
                policy = discord;
                editorSession = new NativeEditorSession(policy, modulePackage);
                // Clients before 356 replaced/removed the root listener contract. The policy
                // still leases the verified editor through its own receive-content MIMEs.
                try {
                    Class<?> root = Class.forName("com.discord.chat.input.views.ChatInputRootView", false, loader);
                    Method setter = root.getMethod("setListener", Class.forName(root.getName() + "$ChatInputListener", false, loader));
                    if (installed.add(setter)) hook(setter).intercept(chain -> {
                        Object result = chain.proceed();
                        if (!nativeActive) return result;
                        EditText editor = discord.configuredEditor(chain.getThisObject());
                        if (editor != null) {
                            if (editorSession.owns(editor)) editorSession.clear();
                            observeReceiver(editor);
                            if (editor.isAttachedToWindow()) scanReceiverAfterLayout();
                        }
                        publishState();
                        return result;
                    });
                } catch (ReflectiveOperationException | LinkageError absent) {
                    if (one.njk.sao.BuildConfig.DEBUG) log(android.util.Log.DEBUG, "SAO",
                        "Discord draft root unavailable; using editor receive-content: " + absent.getClass().getSimpleName());
                }
                composer = Class.forName("com.discord.chat.input.views.DCDChatInput", false, loader);
            } else {
                policy = new WhatsappComposerPolicy();
                editorSession = new NativeEditorSession(policy, modulePackage);
                try { composer = Class.forName("com.whatsapp.mentions.ui.MentionableEntry", false, loader); }
                catch (ClassNotFoundException error) { adapterReady = true; return; } // Runtime role scan can install it.
            }
            installConnectionHook(composer.getMethod("onCreateInputConnection", EditorInfo.class));
            adapterReady = true;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
            warn("Host composer unavailable: " + error.getClass().getSimpleName());
        }
    }
    private void reconnectFocused(EditText view) {
        if (!nativeActive || !view.isAttachedToWindow() || !view.hasFocus()) return;
        // Request a natural IME connection after late listener configuration or hook discovery.
        // Never call onCreateInputConnection ourselves or fabricate the host's wrapper.
        main.post(() -> {
            Activity active = activity.get();
            if (nativeActive && active != null && resumed && active.hasWindowFocus() && view.isAttachedToWindow() && view.hasFocus() &&
                view.getRootView() == active.getWindow().getDecorView().getRootView()) {
                InputMethodManager manager = view.getContext().getSystemService(InputMethodManager.class);
                if (manager != null) manager.restartInput(view);
            }
        });
    }
    private void installGifDispatcher(ClassLoader loader) {
        try {
            InstagramStickerDispatch dispatch = new InstagramStickerDispatch(loader);
            Method method = dispatch.entryPoint();
            if (!installed.add(method)) return;
            hook(method).intercept(chain -> {
                InstagramStickerDispatch.Invocation invocation = dispatch.prepareInvocation(chain.getThisObject(), chain.getArg(1), chain.getArg(2));
                if (!invocation.owned()) return chain.proceed();
                if (invocation.rejected()) return null;
                return chain.proceed(new Object[]{chain.getArg(0), invocation.callback(), chain.getArg(2)});
            });
            dispatch.installed();
        } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
            warn("GIF attachment handler unavailable: " + error.getClass().getSimpleName());
        }
    }
    private void installGifDiagnostics(ClassLoader loader) {
        try {
            InstagramAnimatedContract.enableDiagnostics();
            Class<?> pending = loader.loadClass("X.1jR");
            for (Method method : loader.loadClass("com.instagram.pendingmedia.service.upload.ImageUploadUtil").getDeclaredMethods()) {
                if (!method.getName().equals("A02") || method.getParameterCount() != 2 || !installed.add(method)) continue;
                hook(method).intercept(chain -> {
                    Object upload = chain.getArg(1);
                    if (InstagramAnimatedContract.traces(upload.getClass().getField("A07").get(upload))) {
                        Object failure = chain.getArg(0);
                        Class<?> failureType = failure.getClass();
                        Object category = failureType.getField("A01").get(failure);
                        android.util.Log.i("SAO.InstagramGif", "creation failure=" + (category instanceof Enum<?> value ? value.name() : "unknown") + "; code=" + failureType.getField("A00").getInt(failure));
                        Object reason = failureType.getField("A02").get(failure);
                        if (reason instanceof String text && text.matches("[A-Za-z_0-9 .,:()-]{1,160}"))
                            android.util.Log.i("SAO.InstagramGif", "creation reason=" + text);
                    }
                    return chain.proceed();
                });
            }
            for (Method method : loader.loadClass("com.instagram.pendingmedia.service.upload.FbUploaderUtil").getDeclaredMethods()) {
                if (!method.getName().equals("A01") || method.getParameterCount() != 3 || method.getParameterTypes()[2] != Throwable.class || !installed.add(method)) continue;
                hook(method).intercept(chain -> {
                    Object upload = chain.getArg(0);
                    if (InstagramAnimatedContract.traces(upload.getClass().getField("A07").get(upload))) {
                        Throwable failure = (Throwable) chain.getArg(2);
                        String value = String.valueOf(failure.getMessage());
                        String kind = "unknown";
                        for (String allowed : new String[]{"messenger_gif", "animated_image_attachment", "configure_photo", "rupload_igphoto"})
                            if (value.contains(allowed)) kind = allowed;
                        android.util.Log.i("SAO.InstagramGif", "upload failure=" + failure.getClass().getSimpleName() + "; http404=" + value.contains("404") + "; route=" + kind);
                        if (failure.getClass().getName().equals("X.f6l")) {
                            Object reason = failure.getClass().getField("A02").get(failure);
                            if (reason instanceof String text && text.matches("[A-Za-z_ .,:()-]{1,160}"))
                                android.util.Log.i("SAO.InstagramGif", "upload reason=" + text);
                            android.util.Log.i("SAO.InstagramGif", "upload cause=" + (failure.getCause() == null ? "none" : failure.getCause().getClass().getSimpleName()));
                            Throwable cause = failure.getCause();
                            if (cause != null && cause.getClass().getName().equals("X.pfV")) {
                                Object code = cause.getClass().getMethod("getStatusCode").invoke(cause);
                                android.util.Log.i("SAO.InstagramGif", "upload HTTP status=" + code);
                                Object response = cause.getClass().getField("A00").get(cause);
                                if (response instanceof String text) {
                                    try {
                                        org.json.JSONObject body = new org.json.JSONObject(text);
                                        for (String key : new String[]{"error_code", "error_subcode"}) {
                                            long detail = body.optLong(key, -1);
                                            if (detail >= 0 && detail <= Integer.MAX_VALUE)
                                                android.util.Log.i("SAO.InstagramGif", "upload response " + key + "=" + detail);
                                        }
                                    } catch (org.json.JSONException ignored) { }
                                }
                            }
                        }
                    }
                    return chain.proceed();
                });
            }
            for (Method method : loader.loadClass("X.Jc2").getDeclaredMethods()) {
                if (!method.getName().equals("A02") || method.getParameterCount() != 4 || method.getParameterTypes()[2] != pending || !installed.add(method)) continue;
                hook(method).intercept(chain -> {
                    boolean ours = InstagramAnimatedContract.traces(chain.getArg(2));
                    Object result = chain.proceed();
                    if (ours && result != null) {
                        Object kind = result.getClass().getField("A03").get(result);
                        android.util.Log.i("SAO.InstagramGif", "upload channel=" + (kind instanceof Enum<?> value ? value.name() : "unknown"));
                    }
                    return result;
                });
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
            android.util.Log.i("SAO.InstagramGif", "diagnostic contract unavailable: " + error.getClass().getSimpleName());
        }
    }
    private void warn(String message) { log(android.util.Log.WARN, "SAO", message); }
    private void connect(Context context) {
        host = context;
        if (!bound) bind(context, 0);
    }
    private void bind(Context context, int attempt) {
        if (bound) return;
        bound = true;
        bridgeIo.execute(() -> {
            try {
                moduleUid = context.getPackageManager().getApplicationInfo(modulePackage, 0).uid;
                try {
                    android.content.pm.PackageInfo info = context.getPackageManager().getPackageInfo(processName, 0);
                    hostVersion = info.versionName; hostBuild = Long.toString(info.getLongVersionCode());
                }
                catch (android.content.pm.PackageManager.NameNotFoundException ignored) { }
                Intent intent = new Intent().setComponent(new ComponentName(modulePackage,
                    "one.njk.sao.floating.nativebridge.NativeBridgeService"));
                if (!context.bindService(intent, connection, Context.BIND_AUTO_CREATE)) {
                    bound = false; log(android.util.Log.DEBUG, "SAO", processName + " bind returned false for " + modulePackage);
                }
            } catch (android.content.pm.PackageManager.NameNotFoundException error) {
                bound = false; log(android.util.Log.DEBUG, "SAO", processName + " module package invisible " + modulePackage);
            } catch (RuntimeException error) {
                bound = false; log(android.util.Log.DEBUG, "SAO", processName + " bind failed " + error.getClass().getSimpleName());
            }
            if (!bound) main.post(() -> {
                // Visibility bootstrap may race the first resume. At most three bind attempts
                // per resume, with backoff. No media insertion is retried.
                if (attempt < 2 && resumed) main.postDelayed(() -> {
                    if (resumed) bind(context, attempt + 1);
                }, attempt == 0 ? 250 : 1000);
                else warn((nativeActive ? "Bridge bind rejected for " : "Bridge handshake rejected for ") + processName);
            });
        });
    }
    private void unbind() {
        if (bound && host != null) try { host.unbindService(connection); }
        catch (IllegalArgumentException ignored) { }
        bound = false;
    }
    private final ServiceConnection connection = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder service) {
            bridgeIo.execute(() -> {
                try {
                    INativeBridge.Stub.asInterface(service).registerClient(host.getPackageName(), client);
                    log(android.util.Log.DEBUG, "SAO", processName + " bridge connected");
                }
                catch (Exception error) { main.post(() -> { unbind(); warn("Bridge registration rejected"); }); }
            });
        }
        @Override public void onServiceDisconnected(ComponentName name) {
            nativeActive = false;
            if (editorSession != null) editorSession.clear();
            if (policy != null) policy.reset();
            cachedState = Bundle.EMPTY; // No editor work while SAO is gone; Android may reconnect.
        }
        @Override public void onBindingDied(ComponentName name) {
            boolean wasActive = nativeActive;
            onServiceDisconnected(name); unbind();
            if (wasActive) connect(host); // One state handshake, never an inactive retry loop.
        }
        @Override public void onNullBinding(ComponentName name) { unbind(); warn("Bridge returned no binder"); }
    };
    private void observeReceiver(EditText editor) {
        if (!receiverObserved.add(editor)) return;
        editor.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View view) { scanReceiverAfterLayout(); }
            @Override public void onViewDetachedFromWindow(View view) {
                if (editorSession.owns(editor)) { editorSession.clear(); publishState(); }
            }
        });
        editor.addOnLayoutChangeListener((view, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
            // A late React editor can attach before it has bounds. Observe its first real
            // layout rather than depending on the activity's earlier resume scan.
            if (nativeActive && !editorSession.owns(editor) && right > left && bottom > top &&
                (oldRight == oldLeft || oldBottom == oldTop)) scanReceiverAfterLayout();
        });
    }
    private void scanReceiverAfterLayout() {
        main.post(() -> {
            Activity active = activity.get();
            if (nativeActive && active != null && resumed) scan(active.getWindow().getDecorView(), active);
            publishState();
        });
    }
    private void scan(View view, Activity current) {
        scan(view, current, false);
    }
    private void scan(View view, Activity current, boolean explicitSelection) {
        if (!nativeActive || current != activity.get() || !resumed || policy == null || editorSession == null) return;
        java.util.List<EditText> receivers = new java.util.ArrayList<>();
        scanViews(view, receivers, explicitSelection);
        if (receivers.size() == 1) {
            EditText editor = receivers.get(0);
            // Existing leases are validated by snapshot, never silently re-captured when
            // resuming from the picker. A changed draft must revoke the original token.
            if (!editorSession.owns(editor)) editorSession.captureView(current, editor);
        } else if (receivers.size() > 1) editorSession.clear(); // Ambiguous native drafts stay disabled.
    }
    private void scanViews(View view, java.util.List<EditText> receivers, boolean explicitSelection) {
        if (view instanceof EditText && view.isShown() && view.isEnabled() && policy.isComposer((EditText) view)) {
            EditText editor = (EditText) view;
            if (policy instanceof InstagramComposerPolicy) ((InstagramComposerPolicy) policy).configuredFromEditor(editor, explicitSelection);
            if (policy.viewMimeTypes(editor).length > 0 && editor.getGlobalVisibleRect(new android.graphics.Rect())) {
                receivers.add(editor); observeReceiver(editor);
            }
            try {
                if (installConnectionHook(view.getClass().getMethod("onCreateInputConnection", EditorInfo.class))) reconnectFocused(editor);
            } catch (ReflectiveOperationException | RuntimeException error) { editorSession.clear(); }
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) scanViews(group.getChildAt(i), receivers, explicitSelection);
        }
    }
    private boolean installConnectionHook(Method method) {
        if (!installed.add(method)) return false;
        hook(method).intercept(chain -> {
            Object result = chain.proceed();
            if (!nativeActive || !(chain.getThisObject() instanceof EditText)) return result;
            EditText actual = (EditText) chain.getThisObject();
            Activity active = activity.get();
            if (active != null && policy != null && editorSession != null && actual.hasFocus() && policy.isComposer(actual) &&
                actual.getRootView() == active.getWindow().getDecorView().getRootView() && result instanceof InputConnection) {
                if (policy instanceof InstagramComposerPolicy) ((InstagramComposerPolicy) policy).configuredFromEditor(actual);
                editorSession.capture(active, actual, (InputConnection) result, (EditorInfo) chain.getArg(0));
                publishState();
            }
            return result;
        });
        return true;
    }
    private void publishState() {
        if (!nativeActive) { cachedState = Bundle.EMPTY; return; }
        Bundle state = editorSession == null ? new Bundle() : editorSession.snapshot(activity.get(), resumed);
        if (!adapterReady) state.putString("status", "hooks_unavailable");
        state.putString("host_version", hostVersion);
        state.putString("host_build", hostBuild);
        state.putInt("bridge_revision", NativeBridgeProtocol.REVISION);
        String video = policy == null ? "" : policy.videoStatus();
        String gif = policy == null ? "" : policy.gifStatus();
        state.putString("video_status", video);
        state.putString("gif_status", gif);
        String status = state.getString("status", "waiting_editor") + (video.isEmpty() ? "" : ", video: " + video) + (gif.isEmpty() ? "" : ", gif: " + gif);
        if (!status.equals(lastStatus)) {
            lastStatus = status;
            log(android.util.Log.INFO, "SAO", processName + " native state: " + status);
        }
        cachedState = state;
        if (stateObserver != null) {
            pendingState.set(new Bundle(state));
            notifyState();
        }
    }
    private void notifyState() {
        if (!notificationQueued.compareAndSet(false, true)) return;
        bridgeIo.execute(() -> {
            try {
                Bundle next;
                while ((next = pendingState.getAndSet(null)) != null) {
                    INativeStateObserver observer = stateObserver;
                    if (nativeActive && observer != null) observer.changed(next);
                }
            } catch (android.os.RemoteException error) { stateObserver = null; }
            finally {
                notificationQueued.set(false);
                if (pendingState.get() != null) notifyState();
            }
        });
    }
    private void enforceCaller() {
        // Resolve the installed module UID once per binding. Snapshots do not query
        // PackageManager repeatedly; arbitrary UIDs still cannot call the native client.
        if (moduleUid < 0 || Binder.getCallingUid() != moduleUid)
            throw new SecurityException("Unexpected native caller");
    }
    private final class HostClient extends INativeStickerClient.Stub {
        private final AtomicBoolean inserting = new AtomicBoolean();
        @Override public Bundle snapshot(boolean beginSelection) {
            enforceCaller();
            if (beginSelection) return freshSelection();
            // Binder never waits for the UI thread. Coalesced refreshes validate in-place DM changes.
            if (nativeActive && resumed && refreshQueued.compareAndSet(false, true))
                main.post(() -> { try { publishState(); } finally { refreshQueued.set(false); } });
            return new Bundle(cachedState);
        }
        private Bundle freshSelection() {
            Bundle[] state = {unavailableSelection("unfocused")};
            AtomicBoolean expired = new AtomicBoolean();
            CountDownLatch ready = new CountDownLatch(1);
            main.post(() -> {
                try {
                    Activity current = activity.get();
                    if (!expired.get() && nativeActive && resumed && current != null && current.hasWindowFocus()) {
                        scan(current.getWindow().getDecorView(), current, true);
                        if (!expired.get()) {
                            if (editorSession != null) editorSession.beginSelection(current, true);
                            publishState(); state[0] = new Bundle(cachedState);
                        }
                    }
                } catch (RuntimeException | LinkageError error) {
                    warn("Could not capture the current native editor");
                } finally { ready.countDown(); }
            });
            try {
                if (!ready.await(250, TimeUnit.MILLISECONDS)) { expired.set(true); return unavailableSelection("selection_timeout"); }
                return state[0];
            } catch (InterruptedException error) { expired.set(true); Thread.currentThread().interrupt(); return unavailableSelection("selection_timeout"); }
        }
        private Bundle unavailableSelection(String status) {
            Bundle state = new Bundle();
            state.putString("status", status); state.putString("host_version", hostVersion);
            state.putString("host_build", hostBuild); state.putInt("bridge_revision", NativeBridgeProtocol.REVISION);
            return state;
        }
        @Override public void setActive(boolean active, long generation) {
            enforceCaller(); main.post(() -> applyActive(active, generation));
        }
        @Override public void observe(INativeStateObserver observer) {
            enforceCaller(); main.post(() -> {
                stateObserver = observer; pendingState.set(null);
                if (observer != null) publishState();
            });
        }
        @Override public int insert(Uri uri, String mimeType, String expected, long requestId) {
            enforceCaller();
            return performInsert(uri, mimeType, expected, requestId);
        }
        int performInsertBroadcast(Uri uri, String mimeType, long requestId) {
            if (!nativeActive || uri == null || !"content".equals(uri.getScheme()) ||
                !(modulePackage + ".fileprovider").equals(uri.getAuthority())) return NativeInsertResult.REJECTED.wireValue;
            try {
                NativeInsertResult result = onMain(() -> editorSession != null &&
                    editorSession.insertBroadcast(activity.get(), resumed, uri, mimeType, requestId));
                return result.wireValue;
            } catch (RuntimeException | LinkageError error) {
                warn("Broadcast insert did not return a definitive result");
                return NativeInsertResult.REJECTED.wireValue;
            }
        }
        int performInsert(Uri uri, String mimeType, String expected, long requestId) {
            if (!nativeActive || uri == null || !"content".equals(uri.getScheme()) || !(modulePackage + ".fileprovider").equals(uri.getAuthority())) return NativeInsertResult.REJECTED.wireValue;
            if (!inserting.compareAndSet(false, true)) return NativeInsertResult.REJECTED.wireValue;
            boolean dispatching = false;
            try {
                ComposerPolicy[] selected = new ComposerPolicy[1];
                NativeContentPreparation[] preparation = new NativeContentPreparation[1];
                if (onMain(() -> {
                    Activity current = activity.get();
                    if (current == null || editorSession == null || policy == null) return false;
                    selected[0] = policy;
                    preparation[0] = editorSession.captureContent(current, resumed, uri, mimeType, expected, requestId);
                    return preparation[0] != null;
                }) != NativeInsertResult.ACCEPTED) return NativeInsertResult.REJECTED.wireValue;
                // Binder worker: copying and metadata extraction never block the host UI.
                PreparedNativeContent content = preparation[0].prepare();
                if (content == null) return NativeInsertResult.REJECTED.wireValue;
                dispatching = true;
                return MainThreadDispatch.run(main, () -> {
                    try {
                        boolean accepted = nativeActive && editorSession != null && policy == selected[0] &&
                            editorSession.insert(activity.get(), resumed, uri, mimeType, expected, requestId, content);
                        if (!accepted && one.njk.sao.BuildConfig.DEBUG)
                            android.util.Log.i("SAO.NativeBridge", "prepared insert rejected; reason=" +
                                (!nativeActive ? "inactive" : editorSession == null ? "editor_missing" : policy != selected[0] ? "policy_changed" : editorSession.rejectionReason()));
                        return accepted;
                    }
                    finally { publishState(); }
                }, 3000, () -> bridgeIo.execute(content::close)).wireValue;
            } catch (NativePreparationException error) {
                return NativeInsertResult.PREPARATION_FAILED.wireValue;
            } catch (Exception | LinkageError error) {
                warn("Native media insertion did not return a definitive result");
                return (dispatching ? NativeInsertResult.UNKNOWN : NativeInsertResult.REJECTED).wireValue;
            }
            finally { inserting.set(false); }
        }
        private NativeInsertResult onMain(java.util.function.BooleanSupplier operation) {
            return MainThreadDispatch.run(main, () -> {
                try { return nativeActive && operation.getAsBoolean(); }
                finally { publishState(); }
            }, 3000);
        }
    }
}
