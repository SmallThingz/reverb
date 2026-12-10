//! APK/JNI contract. Names below are declared as ordinary instance native methods,
//! not wrappers; Rust is responsible for any nonvirtual platform super calls.

pub(crate) const APP_ID: &str = "app.smallthingz.reverb";
pub(crate) const PACKAGE: &str = "app/smallthingz/reverb";
pub(crate) const LIBRARY: &str = "reverb";

#[derive(Clone, Copy)]
pub(crate) enum Constructor {
    Empty,
    View,
    InputConnection,
    Token,
    Int,
    Handler,
}

pub(crate) struct Class {
    pub name: &'static str,
    // A descriptor, or an unqualified Reverb class name.
    pub parent: &'static str,
    pub constructor: Constructor,
    pub abstract_class: bool,
    pub interfaces: &'static [&'static str],
    pub methods: &'static [Native],
}

pub(crate) struct Native {
    pub name: &'static str,
    pub signature: &'static str,
    pub protected: bool,
}

macro_rules! natives {
    ($($name:ident $signature:literal $($access:ident)?),* $(,)?) => {
        &[$(Native { name: stringify!($name), signature: $signature,
            protected: natives!(@access $($access)?) }),*]
    };
    (@access protected) => { true };
    (@access) => { false };
}
macro_rules! component {
    ($name:ident, $parent:literal $(, $methods:expr)?) => {
        Class {
            name: stringify!($name),
            parent: $parent,
            constructor: Constructor::Empty,
            abstract_class: false,
            interfaces: &[],
            methods: component!(@methods $($methods)?),
        }
    };
    (@methods $methods:expr) => { $methods };
    (@methods) => { &[] };
}

const TILE: &[Native] = natives![
    onCreate "()V",
    onTileAdded "()V",
    onTileRemoved "()V",
    onStartListening "()V",
    onStopListening "()V",
    onClick "()V",
    onDestroy "()V",
];

const PROVIDER: &[Native] = natives![
    attachInfo "(Landroid/content/Context;Landroid/content/pm/ProviderInfo;)V",
    onCreate "()Z",
    openFile "(Landroid/net/Uri;Ljava/lang/String;)Landroid/os/ParcelFileDescriptor;",
    getType "(Landroid/net/Uri;)Ljava/lang/String;",
    getTypeAnonymous "(Landroid/net/Uri;)Ljava/lang/String;",
    query "(Landroid/net/Uri;[Ljava/lang/String;Ljava/lang/String;[Ljava/lang/String;Ljava/lang/String;)Landroid/database/Cursor;",
    insert "(Landroid/net/Uri;Landroid/content/ContentValues;)Landroid/net/Uri;",
    delete "(Landroid/net/Uri;Ljava/lang/String;[Ljava/lang/String;)I",
    update "(Landroid/net/Uri;Landroid/content/ContentValues;Ljava/lang/String;[Ljava/lang/String;)I",
];

pub(crate) const CLASSES: &[Class] = &[
    component!(MainActivity, "Landroid/app/Activity;", natives![
        onCreate "(Landroid/os/Bundle;)V" protected,
        onStart "()V" protected,
        onResume "()V" protected,
        onPause "()V" protected,
        onStop "()V" protected,
        onWindowFocusChanged "(Z)V",
        onNewIntent "(Landroid/content/Intent;)V" protected,
        onSaveInstanceState "(Landroid/os/Bundle;)V" protected,
        onDestroy "()V" protected,
        onActivityResult "(IILandroid/content/Intent;)V" protected,
        onRequestPermissionsResult "(I[Ljava/lang/String;[I)V",
        onBackPressed "()V",
    ]),
    component!(ReverbApplication, "Landroid/app/Application;", natives![
        onCreate "()V",
        onTrimMemory "(I)V",
        onLowMemory "()V",
        onConfigurationChanged "(Landroid/content/res/Configuration;)V",
    ]),
    component!(ReverbService, "Landroid/app/Service;", natives![
        onCreate "()V",
        onStartCommand "(Landroid/content/Intent;II)I",
        onBind "(Landroid/content/Intent;)Landroid/os/IBinder;",
        onRebind "(Landroid/content/Intent;)V",
        onUnbind "(Landroid/content/Intent;)Z",
        onTaskRemoved "(Landroid/content/Intent;)V",
        onTimeout "(II)V",
        dump "(Ljava/io/FileDescriptor;Ljava/io/PrintWriter;[Ljava/lang/String;)V" protected,
        onTrimMemory "(I)V",
        onLowMemory "()V",
        onDestroy "()V",
    ]),
    component!(RecordingPlaybackService, "Landroid/app/Service;", natives![
        onCreate "()V",
        onStartCommand "(Landroid/content/Intent;II)I",
        onBind "(Landroid/content/Intent;)Landroid/os/IBinder;",
        onDestroy "()V",
    ]),
    component!(BootResumeActivity, "Landroid/app/Activity;", natives![
        onCreate "(Landroid/os/Bundle;)V" protected,
        onResume "()V" protected,
        onWindowFocusChanged "(Z)V",
        onPause "()V" protected,
        onUserLeaveHint "()V" protected,
        onDestroy "()V" protected,
        onBackPressed "()V",
    ]),
    component!(RecordingOpenActivity, "Landroid/app/Activity;", natives![
        onCreate "(Landroid/os/Bundle;)V" protected,
        onResume "()V" protected,
        onPause "()V" protected,
        onWindowFocusChanged "(Z)V",
        onDestroy "()V" protected,
    ]),
    component!(BootCompletedReceiver, "Landroid/content/BroadcastReceiver;", natives![
        onReceive "(Landroid/content/Context;Landroid/content/Intent;)V",
    ]),
    Class { abstract_class: true, ..component!(RecordingTileService, "Landroid/service/quicksettings/TileService;", TILE) },
    component!(OneShotRecordingTileService, "RecordingTileService"),
    component!(LoopingRecordingTileService, "RecordingTileService"),
    Class { abstract_class: true, ..component!(QuickSaveTileService, "Landroid/service/quicksettings/TileService;", TILE) },
    component!(LoopingQuickSaveTileService, "QuickSaveTileService"),
    component!(OneShotQuickSaveTileService, "QuickSaveTileService"),
    component!(QuickSaveTile3, "QuickSaveTileService"),
    component!(QuickSaveTile4, "QuickSaveTileService"),
    component!(QuickSaveTile5, "QuickSaveTileService"),
    component!(QuickSaveTile6, "QuickSaveTileService"),
    component!(QuickSaveTile7, "QuickSaveTileService"),
    component!(QuickSaveTile8, "QuickSaveTileService"),
    component!(VerifiedRecordingProvider, "Landroid/content/ContentProvider;", PROVIDER),
    component!(VerifiedRecordingFileProvider, "Landroid/content/ContentProvider;", PROVIDER),
    Class {
        constructor: Constructor::View,
        interfaces: &[
            "Landroid/view/ViewTreeObserver$OnPreDrawListener;",
            "Landroid/view/ViewTreeObserver$OnGlobalLayoutListener;",
        ],
        ..component!(NativeView, "Landroid/view/View;", natives![
            onPreDraw "()Z",
            onGlobalLayout "()V",
            onDraw "(Landroid/graphics/Canvas;)V" protected,
            onTouchEvent "(Landroid/view/MotionEvent;)Z",
            onSizeChanged "(IIII)V" protected,
            onAttachedToWindow "()V" protected,
            onDetachedFromWindow "()V" protected,
            onVisibilityChanged "(Landroid/view/View;I)V" protected,
            onWindowVisibilityChanged "(I)V" protected,
            onWindowFocusChanged "(Z)V",
            onKeyDown "(ILandroid/view/KeyEvent;)Z",
            onKeyUp "(ILandroid/view/KeyEvent;)Z",
            onKeyMultiple "(IILandroid/view/KeyEvent;)Z",
            onGenericMotionEvent "(Landroid/view/MotionEvent;)Z",
            onApplyWindowInsets "(Landroid/view/WindowInsets;)Landroid/view/WindowInsets;",
            onInitializeAccessibilityNodeInfo "(Landroid/view/accessibility/AccessibilityNodeInfo;)V",
            getAccessibilityNodeProvider "()Landroid/view/accessibility/AccessibilityNodeProvider;",
            performAccessibilityAction "(ILandroid/os/Bundle;)Z",
            dispatchHoverEvent "(Landroid/view/MotionEvent;)Z",
            onCheckIsTextEditor "()Z",
            onCreateInputConnection "(Landroid/view/inputmethod/EditorInfo;)Landroid/view/inputmethod/InputConnection;",
        ])
    },
    Class {
        constructor: Constructor::Int,
        ..component!(NativeInsetsAnimation, "Landroid/view/WindowInsetsAnimation$Callback;", natives![
            onPrepare "(Landroid/view/WindowInsetsAnimation;)V",
            onStart "(Landroid/view/WindowInsetsAnimation;Landroid/view/WindowInsetsAnimation$Bounds;)Landroid/view/WindowInsetsAnimation$Bounds;",
            onProgress "(Landroid/view/WindowInsets;Ljava/util/List;)Landroid/view/WindowInsets;",
            onEnd "(Landroid/view/WindowInsetsAnimation;)V",
        ])
    },
    Class {
        constructor: Constructor::Token,
        interfaces: &["Ljava/lang/Runnable;"],
        ..component!(NativeDispatch, "Ljava/lang/Object;", natives![run "()V"])
    },
    Class {
        interfaces: &["Ljava/lang/Thread$UncaughtExceptionHandler;"],
        ..component!(NativeUncaughtExceptionHandler, "Ljava/lang/Object;", natives![
            uncaughtException "(Ljava/lang/Thread;Ljava/lang/Throwable;)V",
        ])
    },
    Class {
        constructor: Constructor::Token,
        interfaces: &["Landroid/content/ServiceConnection;"],
        ..component!(NativeCaptureConnection, "Ljava/lang/Object;", natives![
            onServiceConnected "(Landroid/content/ComponentName;Landroid/os/IBinder;)V",
            onServiceDisconnected "(Landroid/content/ComponentName;)V",
            onBindingDied "(Landroid/content/ComponentName;)V",
            onNullBinding "(Landroid/content/ComponentName;)V",
        ])
    },
    Class {
        constructor: Constructor::Token,
        interfaces: &["Ljava/lang/Runnable;"],
        ..component!(NativeTileUnlock, "Ljava/lang/Object;", natives![run "()V"])
    },
    Class {
        constructor: Constructor::Token,
        interfaces: &["Ljava/util/function/Consumer;"],
        ..component!(NativeTileAddConsumer, "Ljava/lang/Object;", natives![accept "(Ljava/lang/Object;)V"])
    },
    Class {
        constructor: Constructor::Token,
        interfaces: &["Landroid/view/ViewTreeObserver$OnDrawListener;"],
        ..component!(NativeBootDrawListener, "Ljava/lang/Object;", natives![onDraw "()V"])
    },
    Class {
        interfaces: &["Landroid/view/View$OnApplyWindowInsetsListener;"],
        ..component!(NativeBootInsetsListener, "Ljava/lang/Object;", natives![
            onApplyWindowInsets "(Landroid/view/View;Landroid/view/WindowInsets;)Landroid/view/WindowInsets;",
        ])
    },
    component!(NativeBootAvailabilityReceiver, "Landroid/content/BroadcastReceiver;", natives![
        onReceive "(Landroid/content/Context;Landroid/content/Intent;)V",
    ]),
    Class {
        interfaces: &["Landroid/app/AppOpsManager$OnOpChangedListener;"],
        ..component!(NativeBootOverlayListener, "Ljava/lang/Object;", natives![
            onOpChanged "(Ljava/lang/String;Ljava/lang/String;)V",
        ])
    },
    Class {
        constructor: Constructor::Token,
        interfaces: &["Landroid/window/OnBackInvokedCallback;"],
        ..component!(NativeBootBackCallback, "Ljava/lang/Object;", natives![onBackInvoked "()V"])
    },
    // The API 34 interface must not be needed when the API 33-only fallback loads.
    Class {
        constructor: Constructor::Token,
        interfaces: &["Landroid/window/OnBackInvokedCallback;"],
        ..component!(NativeBackInvokedCallback, "Ljava/lang/Object;", natives![onBackInvoked "()V"])
    },
    Class {
        constructor: Constructor::Token,
        interfaces: &["Landroid/window/OnBackAnimationCallback;"],
        ..component!(NativeBackAnimationCallback, "Ljava/lang/Object;", natives![
            onBackInvoked "()V",
            onBackStarted "(Landroid/window/BackEvent;)V",
            onBackProgressed "(Landroid/window/BackEvent;)V",
            onBackCancelled "()V",
        ])
    },
    Class {
        interfaces: &["Landroid/content/ComponentCallbacks;"],
        ..component!(NativeDisplayNightCallback, "Ljava/lang/Object;", natives![
            onConfigurationChanged "(Landroid/content/res/Configuration;)V",
            onLowMemory "()V",
        ])
    },
    component!(NativePresentationReceiver, "Landroid/content/BroadcastReceiver;", natives![
        onReceive "(Landroid/content/Context;Landroid/content/Intent;)V",
    ]),
    Class {
        constructor: Constructor::Handler,
        ..component!(NativeTimeFormatObserver, "Landroid/database/ContentObserver;", natives![
            onChange "(Z)V",
        ])
    },
    Class {
        interfaces: &["Landroid/app/Application$ActivityLifecycleCallbacks;"],
        ..component!(NativeActivityLifecycleCallback, "Ljava/lang/Object;", natives![
            onActivityCreated "(Landroid/app/Activity;Landroid/os/Bundle;)V",
            onActivityStarted "(Landroid/app/Activity;)V",
            onActivityResumed "(Landroid/app/Activity;)V",
            onActivityPaused "(Landroid/app/Activity;)V",
            onActivityStopped "(Landroid/app/Activity;)V",
            onActivitySaveInstanceState "(Landroid/app/Activity;Landroid/os/Bundle;)V",
            onActivityDestroyed "(Landroid/app/Activity;)V",
        ])
    },
    Class {
        constructor: Constructor::Token,
        ..component!(NativeAccessibilityProvider, "Landroid/view/accessibility/AccessibilityNodeProvider;", natives![
            createAccessibilityNodeInfo "(I)Landroid/view/accessibility/AccessibilityNodeInfo;",
            performAction "(IILandroid/os/Bundle;)Z",
            findFocus "(I)Landroid/view/accessibility/AccessibilityNodeInfo;",
            findAccessibilityNodeInfosByText "(Ljava/lang/String;I)Ljava/util/List;",
        ])
    },
    Class {
        constructor: Constructor::Token,
        interfaces: &["Landroid/media/AudioManager$OnAudioFocusChangeListener;"],
        ..component!(NativeAudioFocusListener, "Ljava/lang/Object;", natives![onAudioFocusChange "(I)V"])
    },
    Class {
        constructor: Constructor::Token,
        ..component!(NativePlaybackMediaCallback, "Landroid/media/session/MediaSession$Callback;", natives![
            onPlay "()V",
            onPause "()V",
            onStop "()V",
            onSeekTo "(J)V",
        ])
    },
    Class {
        constructor: Constructor::Token,
        ..component!(NativePlaybackNoisyReceiver, "Landroid/content/BroadcastReceiver;", natives![
            onReceive "(Landroid/content/Context;Landroid/content/Intent;)V",
        ])
    },
    Class {
        constructor: Constructor::Token,
        ..component!(NativeRecordingCallback, "Landroid/media/AudioManager$AudioRecordingCallback;", natives![
            onRecordingConfigChanged "(Ljava/util/List;)V",
        ])
    },
    Class {
        interfaces: &["Ljava/util/concurrent/Executor;"],
        ..component!(NativeExecutor, "Ljava/lang/Object;", natives![execute "(Ljava/lang/Runnable;)V"])
    },
    Class {
        interfaces: &["Landroid/database/DatabaseErrorHandler;"],
        ..component!(NativeDatabaseErrorHandler, "Ljava/lang/Object;", natives![
            onCorruption "(Landroid/database/sqlite/SQLiteDatabase;)V",
        ])
    },
    Class {
        constructor: Constructor::InputConnection,
        ..component!(NativeInputConnection, "Landroid/view/inputmethod/BaseInputConnection;", natives![
            getTextBeforeCursor "(II)Ljava/lang/CharSequence;",
            getTextAfterCursor "(II)Ljava/lang/CharSequence;",
            getSelectedText "(I)Ljava/lang/CharSequence;",
            getSurroundingText "(III)Landroid/view/inputmethod/SurroundingText;",
            takeSnapshot "()Landroid/view/inputmethod/TextSnapshot;",
            getCursorCapsMode "(I)I",
            getExtractedText "(Landroid/view/inputmethod/ExtractedTextRequest;I)Landroid/view/inputmethod/ExtractedText;",
            commitText "(Ljava/lang/CharSequence;I)Z",
            commitCorrection "(Landroid/view/inputmethod/CorrectionInfo;)Z",
            replaceText "(IILjava/lang/CharSequence;ILandroid/view/inputmethod/TextAttribute;)Z",
            setComposingText "(Ljava/lang/CharSequence;I)Z",
            setComposingRegion "(II)Z",
            finishComposingText "()Z",
            setSelection "(II)Z",
            deleteSurroundingText "(II)Z",
            deleteSurroundingTextInCodePoints "(II)Z",
            beginBatchEdit "()Z",
            endBatchEdit "()Z",
            performEditorAction "(I)Z",
            performContextMenuAction "(I)Z",
            performPrivateCommand "(Ljava/lang/String;Landroid/os/Bundle;)Z",
            reportFullscreenMode "(Z)Z",
            sendKeyEvent "(Landroid/view/KeyEvent;)Z",
            closeConnection "()V",
        ])
    },
];

pub(crate) fn descriptor(name: &str) -> String {
    if name.starts_with('L') && name.ends_with(';') {
        name.to_owned()
    } else {
        format!("L{PACKAGE}/{name};")
    }
}
