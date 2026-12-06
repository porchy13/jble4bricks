/*
 * BleBridge.c — Linux BlueZ BLE bridge implementation.
 *
 * Uses GLib / GDBus to communicate with BlueZ over the D-Bus system bus.
 * A dedicated GLib main loop thread owns the D-Bus connection and handles
 * all D-Bus signal callbacks.
 *
 * Threading model
 * ───────────────
 * All D-Bus operations (call_sync, signal_subscribe, signal_unsubscribe) are
 * executed on the GLib main-loop thread via g_main_context_invoke_full().
 * JNI entry points post a work item and then block on a GMutex/GCond pair
 * until the loop thread completes the work and signals the result.
 * This eliminates the cross-thread GDBus deadlock that arises when
 * g_dbus_connection_call_sync() is called from a thread that does not own
 * the GMainContext that the connection was created on.
 *
 * JNI callbacks (onDeviceFound, onNotification) fire from the GLib
 * main-loop thread after AttachCurrentThreadAsDaemon / DetachCurrentThread.
 *
 * BlueZ D-Bus interfaces used:
 *   org.freedesktop.DBus.ObjectManager  — GetManagedObjects, InterfacesAdded
 *   org.bluez.Adapter1                  — StartDiscovery, StopDiscovery
 *   org.bluez.Device1                   — Connect, Disconnect
 *   org.bluez.GattService1              — (discovery only, via GetManagedObjects)
 *   org.bluez.GattCharacteristic1       — ReadValue, WriteValue,
 *                                         StartNotify, StopNotify
 *   org.freedesktop.DBus.Properties     — PropertiesChanged (notifications and
 *                                         device advertisements), GetAll
 */

#include "BleBridge.h"

#include <gio/gio.h>
#include <glib.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

/* ──────────────────────────────────────────────────────────────────────────
   Constants
   ────────────────────────────────────────────────────────────────────────── */

#define BLUEZ_BUS_NAME          "org.bluez"
#define BLUEZ_ADAPTER_IFACE     "org.bluez.Adapter1"
#define BLUEZ_DEVICE_IFACE      "org.bluez.Device1"
#define BLUEZ_GATT_SVC_IFACE    "org.bluez.GattService1"
#define BLUEZ_GATT_CHAR_IFACE   "org.bluez.GattCharacteristic1"
#define DBUS_OM_IFACE           "org.freedesktop.DBus.ObjectManager"
#define DBUS_PROPS_IFACE        "org.freedesktop.DBus.Properties"
#define BLUEZ_ADAPTER_PATH      "/org/bluez/hci0"

/* ──────────────────────────────────────────────────────────────────────────
   Structs
   ────────────────────────────────────────────────────────────────────────── */

/**
 * Holds all state needed for a single BLE scanner context.
 * Heap-allocated in nativeInit; freed in nativeDestroy.
 */
typedef struct BleContext {
    GDBusConnection *bus;            /* D-Bus system bus connection (loop-thread owned) */
    GMainContext    *mainCtx;        /* Dedicated GMainContext for the loop thread      */
    GMainLoop       *loop;           /* GLib main loop driving all D-Bus signals        */
    GThread         *loopThread;     /* Thread running the GLib main loop               */
    JavaVM          *jvm;            /* Cached JVM pointer for AttachCurrentThread      */
    jobject          callbacks;      /* JNI global ref to LinuxBleNativeCallbacks       */
    jmethodID        onDeviceFoundMid;  /* LinuxBleNativeCallbacks.onDeviceFound        */
    jmethodID        onNotificationMid; /* LinuxBleNativeCallbacks.onNotification       */
    GMutex           initMutex;      /* Protects initDone / initError                   */
    GCond            initCond;       /* Signalled when loop is running                  */
    gboolean         initDone;       /* Set to TRUE once the loop is ready              */
    gboolean         initError;      /* Set to TRUE if bus connection failed            */
    gboolean         scanning;       /* Whether StartDiscovery was called               */
    guint            ifaceAddedSub;  /* D-Bus signal subscription ID                    */
    guint            devPropsSub;    /* PropertiesChanged on Device1 while scanning     */
    gchar           *scanServiceUuid; /* Normalised service UUID filter, or NULL       */
} BleContext;

/**
 * Key used to map (serviceUuid, characteristicUuid) → D-Bus object path.
 */
typedef struct CharKey {
    char *serviceUuid;
    char *characteristicUuid;
} CharKey;

/**
 * Value stored in BleConnectionContext.charPaths for each discovered
 * characteristic.  Bundles the D-Bus object path with the GATT Flags so
 * that do_write can choose the ATT write type without an extra D-Bus round-trip.
 */
typedef struct CharEntry {
    gchar    *dbuspath;              /* BlueZ D-Bus object path (owned) */
    gboolean  supportsWriteCommand;  /* TRUE if Flags contains "write-without-response" */
} CharEntry;

/**
 * Holds all state for a single GATT connection to a remote device.
 * Heap-allocated in nativeConnect; freed in nativeDisconnect.
 */
typedef struct BleConnectionContext {
    char        *devicePath;    /* BlueZ D-Bus object path of the device    */
    BleContext  *ctx;           /* Back-pointer to the owning BleContext     */
    GHashTable  *charPaths;     /* CharKey* → CharEntry* (characteristic metadata) */
    GHashTable  *notifySubs;    /* gchar* (char path) → guint (signal sub ID) */
    jlong        selfPtr;       /* This pointer cast to jlong (for callbacks) */
} BleConnectionContext;

/* ──────────────────────────────────────────────────────────────────────────
   Invoke-on-loop-thread helpers
   ────────────────────────────────────────────────────────────────────────── */

/**
 * Generic synchronisation envelope used to hand work to the GLib main-loop
 * thread and collect the result.  The calling thread posts the work via
 * g_main_context_invoke_full(), then waits on invoke_cond.  The loop thread
 * executes the work function, stores any result in the envelope, sets
 * invoke_done = TRUE, and signals invoke_cond.
 */
typedef struct InvokeEnv {
    GMutex    mutex;
    GCond     cond;
    gboolean  done;
    gpointer  data;   /* caller-supplied payload (work-specific struct)     */
} InvokeEnv;

/**
 * Initialises an InvokeEnv on the stack or heap.
 *
 * @param env the envelope to initialise
 * @param data caller-supplied payload pointer
 */
static void invoke_env_init(InvokeEnv *env, gpointer data) {
    g_mutex_init(&env->mutex);
    g_cond_init(&env->cond);
    env->done = FALSE;
    env->data = data;
}

/**
 * Signals completion from the loop thread, then clears the envelope's
 * synchronisation primitives.  Must be called exactly once per invoke_env_init.
 *
 * @param env the envelope to signal and clear
 */
static void invoke_env_signal(InvokeEnv *env) {
    g_mutex_lock(&env->mutex);
    env->done = TRUE;
    g_cond_signal(&env->cond);
    g_mutex_unlock(&env->mutex);
}

/**
 * Waits on an InvokeEnv until the loop thread signals completion.
 * Also clears the synchronisation primitives.
 * Must be called from the thread that called invoke_env_init().
 *
 * @param env the envelope to wait on
 */
static void invoke_env_wait(InvokeEnv *env) {
    g_mutex_lock(&env->mutex);
    while (!env->done) {
        g_cond_wait(&env->cond, &env->mutex);
    }
    g_mutex_unlock(&env->mutex);
    g_mutex_clear(&env->mutex);
    g_cond_clear(&env->cond);
}

/* ──────────────────────────────────────────────────────────────────────────
   Internal helpers — JNI thread attach/detach
   ────────────────────────────────────────────────────────────────────────── */

/**
 * Attaches the calling thread to the JVM as a daemon thread and returns a
 * valid JNIEnv*.  Must be paired with detach_thread().
 *
 * @param jvm the JavaVM obtained during nativeInit
 * @return JNIEnv* for the current thread, or NULL on failure
 */
static JNIEnv *attach_thread(JavaVM *jvm) {
    JNIEnv *env = NULL;
    (*jvm)->AttachCurrentThreadAsDaemon(jvm, (void **) &env, NULL);
    return env;
}

/**
 * Detaches the calling thread from the JVM.
 *
 * @param jvm the JavaVM obtained during nativeInit
 */
static void detach_thread(JavaVM *jvm) {
    (*jvm)->DetachCurrentThread(jvm);
}

/* ──────────────────────────────────────────────────────────────────────────
   Internal helpers — CharKey hash table
   ────────────────────────────────────────────────────────────────────────── */

/** Hashes a CharKey by combining service UUID and characteristic UUID. */
static guint char_key_hash(gconstpointer k) {
    const CharKey *key = (const CharKey *) k;
    return g_str_hash(key->serviceUuid) ^ g_str_hash(key->characteristicUuid);
}

/** Compares two CharKey values for equality. */
static gboolean char_key_equal(gconstpointer a, gconstpointer b) {
    const CharKey *ka = (const CharKey *) a;
    const CharKey *kb = (const CharKey *) b;
    return g_str_equal(ka->serviceUuid, kb->serviceUuid)
        && g_str_equal(ka->characteristicUuid, kb->characteristicUuid);
}

/** Frees a heap-allocated CharKey. */
static void char_key_free(gpointer k) {
    CharKey *key = (CharKey *) k;
    g_free(key->serviceUuid);
    g_free(key->characteristicUuid);
    g_free(key);
}

/** Frees a heap-allocated CharEntry. */
static void char_entry_free(gpointer v) {
    CharEntry *entry = (CharEntry *) v;
    g_free(entry->dbuspath);
    g_free(entry);
}

/* ──────────────────────────────────────────────────────────────────────────
   Internal helpers — characteristic path lookup
   ────────────────────────────────────────────────────────────────────────── */

/**
 * Queries org.freedesktop.DBus.ObjectManager.GetManagedObjects on BlueZ and
 * populates conn->charPaths with (serviceUuid, charUuid) → D-Bus path entries
 * for all characteristics belonging to the given device.
 *
 * Must be called from the GLib main-loop thread.
 *
 * @param conn the connection context to populate
 */
static void discover_characteristics(BleConnectionContext *conn) {
    GError  *err    = NULL;
    GVariant *reply = g_dbus_connection_call_sync(
            conn->ctx->bus,
            BLUEZ_BUS_NAME,
            "/",                        /* ObjectManager is at root path */
            DBUS_OM_IFACE,
            "GetManagedObjects",
            NULL,
            G_VARIANT_TYPE("(a{oa{sa{sv}}})"),
            G_DBUS_CALL_FLAGS_NONE,
            -1,
            NULL,
            &err);

    if (err != NULL) {
        g_error_free(err);
        return;
    }

    GVariant    *objects   = g_variant_get_child_value(reply, 0);
    GVariantIter obj_iter;
    g_variant_iter_init(&obj_iter, objects);

    const gchar *obj_path;
    GVariant    *iface_dict;

    while (g_variant_iter_next(&obj_iter, "{&o@a{sa{sv}}}", &obj_path, &iface_dict)) {
        /* Only consider objects under the device D-Bus path */
        if (!g_str_has_prefix(obj_path, conn->devicePath)) {
            g_variant_unref(iface_dict);
            continue;
        }

        GVariant *char_props = g_variant_lookup_value(
                iface_dict, BLUEZ_GATT_CHAR_IFACE, G_VARIANT_TYPE("a{sv}"));
        if (char_props == NULL) {
            g_variant_unref(iface_dict);
            continue;
        }

        /* Read the UUID and Service properties of this characteristic */
        GVariant *uuid_v    = g_variant_lookup_value(char_props, "UUID",
                G_VARIANT_TYPE_STRING);
        GVariant *service_v = g_variant_lookup_value(char_props, "Service",
                G_VARIANT_TYPE_OBJECT_PATH);

        if (uuid_v != NULL && service_v != NULL) {
            const gchar *char_uuid    = g_variant_get_string(uuid_v, NULL);
            const gchar *service_path = g_variant_get_string(service_v, NULL);

            /* Look up the service UUID from the service path */
            GVariant *svc_ifaces = g_variant_lookup_value(
                    objects, service_path,
                    G_VARIANT_TYPE("a{sa{sv}}"));
            if (svc_ifaces != NULL) {
                GVariant *svc_props = g_variant_lookup_value(
                        svc_ifaces, BLUEZ_GATT_SVC_IFACE,
                        G_VARIANT_TYPE("a{sv}"));
                if (svc_props != NULL) {
                    GVariant *svc_uuid_v = g_variant_lookup_value(
                            svc_props, "UUID", G_VARIANT_TYPE_STRING);
                    if (svc_uuid_v != NULL) {
                        const gchar *svc_uuid = g_variant_get_string(svc_uuid_v, NULL);

                        /*
                         * Check whether this characteristic supports write-without-response
                         * by inspecting the "Flags" property (type as — array of strings).
                         * BlueZ sets "write-without-response" in Flags when the characteristic
                         * has the ATT Write Command property (0x04).  We use this to pick the
                         * correct ATT write type in do_write rather than hard-coding one type.
                         */
                        gboolean supports_cmd = FALSE;
                        GVariant *flags_v = g_variant_lookup_value(char_props,
                                "Flags", G_VARIANT_TYPE("as"));
                        if (flags_v != NULL) {
                            GVariantIter flags_iter;
                            g_variant_iter_init(&flags_iter, flags_v);
                            const gchar *flag;
                            while (g_variant_iter_next(&flags_iter, "&s", &flag)) {
                                if (g_str_equal(flag, "write-without-response")) {
                                    supports_cmd = TRUE;
                                    break;
                                }
                            }
                            g_variant_unref(flags_v);
                        }

                        CharKey *key = g_new(CharKey, 1);
                        key->serviceUuid        = g_utf8_strdown(svc_uuid, -1);
                        key->characteristicUuid = g_utf8_strdown(char_uuid, -1);

                        CharEntry *entry = g_new(CharEntry, 1);
                        entry->dbuspath             = g_strdup(obj_path);
                        entry->supportsWriteCommand = supports_cmd;

                        g_hash_table_insert(conn->charPaths, key, entry);

                        g_variant_unref(svc_uuid_v);
                    }
                    g_variant_unref(svc_props);
                }
                g_variant_unref(svc_ifaces);
            }
        }

        if (uuid_v    != NULL) { g_variant_unref(uuid_v); }
        if (service_v != NULL) { g_variant_unref(service_v); }
        g_variant_unref(char_props);
        g_variant_unref(iface_dict);
    }

    g_variant_unref(objects);
    g_variant_unref(reply);
}

/**
 * Looks up the CharEntry for a GATT characteristic given its service UUID and
 * characteristic UUID.
 *
 * @param conn           the connection context
 * @param serviceUuid    service UUID (UTF-8, lower-case)
 * @param charUuid       characteristic UUID (UTF-8, lower-case)
 * @return the CharEntry, or NULL if not found
 */
static const CharEntry *lookup_char_entry(BleConnectionContext *conn,
                                          const gchar *serviceUuid,
                                          const gchar *charUuid) {
    CharKey key;
    /* cast away const for lookup — hash table only reads the key */
    key.serviceUuid        = (gchar *) serviceUuid;
    key.characteristicUuid = (gchar *) charUuid;
    return (const CharEntry *) g_hash_table_lookup(conn->charPaths, &key);
}

/**
 * Throws a ch.varani.bricks.ble.api.BleException in the calling Java thread.
 * The JNI function must return right after calling this.
 *
 * JNI: FindClass + ThrowNew.
 */
static void throw_ble_exception(JNIEnv *env, const gchar *message) {
    fprintf(stderr, "[BLE] %s\n", message);
    jclass cls = (*env)->FindClass(env, "ch/varani/bricks/ble/api/BleException");
    if (cls != NULL) {
        (*env)->ThrowNew(env, cls, message);
        (*env)->DeleteLocalRef(env, cls);
    }
    /* If FindClass failed, a NoClassDefFoundError is already pending. */
}

/* ──────────────────────────────────────────────────────────────────────────
   PropertiesChanged signal handler — GATT notifications
   ────────────────────────────────────────────────────────────────────────── */

/**
 * Callback invoked by GDBus when a PropertiesChanged signal arrives on a
 * GattCharacteristic1 object.  Extracts the "Value" property change and
 * calls LinuxBleNativeCallbacks.onNotification() on the Java side.
 *
 * Runs on the GLib main-loop thread.
 *
 * D-Bus signal: org.freedesktop.DBus.Properties.PropertiesChanged
 * Sender:       org.bluez
 * Interface:    org.bluez.GattCharacteristic1
 * Signal body:  (sa{sv}as)  interface, changed_props, invalidated
 *
 * @param connection   D-Bus connection (unused)
 * @param sender_name  sender bus name (unused)
 * @param object_path  D-Bus object path of the characteristic
 * @param interface_name interface that emitted the signal (unused)
 * @param signal_name  signal name (unused)
 * @param parameters   GVariant tuple (sa{sv}as)
 * @param user_data    pointer to BleConnectionContext
 */
static void on_properties_changed(GDBusConnection  *connection,
                                  const gchar      *sender_name,
                                  const gchar      *object_path,
                                  const gchar      *interface_name,
                                  const gchar      *signal_name,
                                  GVariant         *parameters,
                                  gpointer          user_data) {
    (void) connection;
    (void) sender_name;
    (void) interface_name;
    (void) signal_name;

    BleConnectionContext *conn = (BleConnectionContext *) user_data;

    GVariant *iface_v       = g_variant_get_child_value(parameters, 0);
    GVariant *changed_props = g_variant_get_child_value(parameters, 1);

    const gchar *iface = g_variant_get_string(iface_v, NULL);
    if (!g_str_equal(iface, BLUEZ_GATT_CHAR_IFACE)) {
        g_variant_unref(iface_v);
        g_variant_unref(changed_props);
        return;
    }

    GVariant *value_v = g_variant_lookup_value(changed_props, "Value",
            G_VARIANT_TYPE("ay"));

    if (value_v != NULL) {
        gsize   len  = 0;
        const guint8 *raw = g_variant_get_fixed_array(value_v, &len,
                sizeof(guint8));

        /* Find the service + characteristic UUIDs for this object path */
        const gchar *svc_uuid  = NULL;
        const gchar *char_uuid = NULL;
        GHashTableIter it;
        gpointer key_ptr, val_ptr;
        g_hash_table_iter_init(&it, conn->charPaths);
        while (g_hash_table_iter_next(&it, &key_ptr, &val_ptr)) {
            CharEntry *entry = (CharEntry *) val_ptr;
            if (g_str_equal(entry->dbuspath, object_path)) {
                CharKey *k = (CharKey *) key_ptr;
                svc_uuid   = k->serviceUuid;
                char_uuid  = k->characteristicUuid;
                break;
            }
        }

        if (svc_uuid != NULL && char_uuid != NULL) {
            JavaVM *jvm = conn->ctx->jvm;
            JNIEnv *env = attach_thread(jvm);
            if (env != NULL) {
                jbyteArray jval = (*env)->NewByteArray(env, (jsize) len);
                if (jval != NULL && raw != NULL) {
                    (*env)->SetByteArrayRegion(env, jval, 0, (jsize) len,
                            (const jbyte *) raw);
                }
                jstring jsvc  = (*env)->NewStringUTF(env, svc_uuid);
                jstring jchr  = (*env)->NewStringUTF(env, char_uuid);
                (*env)->CallVoidMethod(env,
                        conn->ctx->callbacks,
                        conn->ctx->onNotificationMid,
                        conn->selfPtr,
                        jsvc, jchr, jval);
                if (jval  != NULL) { (*env)->DeleteLocalRef(env, jval); }
                if (jsvc  != NULL) { (*env)->DeleteLocalRef(env, jsvc); }
                if (jchr  != NULL) { (*env)->DeleteLocalRef(env, jchr); }
                detach_thread(jvm);
            }
        }

        g_variant_unref(value_v);
    }

    g_variant_unref(iface_v);
    g_variant_unref(changed_props);
}

/* ──────────────────────────────────────────────────────────────────────────
   Device reporting helper — shared by InterfacesAdded and scan-start cache
   ────────────────────────────────────────────────────────────────────────── */

/** Suffix of the Bluetooth Base UUID, used to expand 16- and 32-bit UUIDs. */
#define BLUETOOTH_BASE_UUID_SUFFIX "-0000-1000-8000-00805f9b34fb"

/**
 * Normalises a service UUID to the lowercase 128-bit form used by BlueZ in
 * the org.bluez.Device1 "UUIDs" property.  16-bit ("180a") and 32-bit
 * ("0000180a") short forms are expanded with the Bluetooth Base UUID.
 *
 * @param uuid UUID string as given by the caller; may be NULL
 * @return a newly allocated normalised string (free with g_free), or NULL
 *         when uuid is NULL or empty
 */
static gchar *normalize_service_uuid(const gchar *uuid) {
    if (uuid == NULL || uuid[0] == '\0') {
        return NULL;
    }
    gchar *lower = g_ascii_strdown(uuid, -1);
    gchar *full;
    switch (strlen(lower)) {
        case 4:
            full = g_strconcat("0000", lower, BLUETOOTH_BASE_UUID_SUFFIX, NULL);
            break;
        case 8:
            full = g_strconcat(lower, BLUETOOTH_BASE_UUID_SUFFIX, NULL);
            break;
        default:
            return lower;
    }
    g_free(lower);
    return full;
}

/**
 * Tells whether an org.bluez.Device1 properties dict advertises a service.
 *
 * BlueZ fills the "UUIDs" property (type as) of an LE device from the
 * service UUIDs found in its advertising and scan response data.
 *
 * @param dev_props    GVariant a{sv} properties dict from org.bluez.Device1
 * @param service_uuid normalised lowercase 128-bit UUID
 * @return TRUE if the UUID is listed
 */
static gboolean device_advertises_service(GVariant    *dev_props,
                                          const gchar *service_uuid) {
    GVariant *uuids_v = g_variant_lookup_value(dev_props, "UUIDs",
            G_VARIANT_TYPE_STRING_ARRAY);
    if (uuids_v == NULL) {
        return FALSE;
    }
    gboolean found = FALSE;
    gsize count = 0;
    const gchar **uuids = g_variant_get_strv(uuids_v, &count);
    for (gsize i = 0; i < count && !found; i++) {
        found = g_ascii_strcasecmp(uuids[i], service_uuid) == 0;
    }
    g_free(uuids);
    g_variant_unref(uuids_v);
    return found;
}

/**
 * Reports a single org.bluez.Device1 object to the Java onDeviceFound
 * callback.  Called both from on_interfaces_added (new advertisement) and
 * from emit_cached_devices (pre-existing BlueZ object tree entries).
 *
 * When a service UUID filter is active (ctx->scanServiceUuid), devices that
 * do not advertise that service are not reported.  They may be reported
 * later, when BlueZ adds the UUID from a scan response.
 *
 * Must be called from the GLib main-loop thread (or with the loop thread
 * attached to the JVM).  Attaches the current thread to the JVM, fires the
 * callback, then detaches.  No-op if the JNI attach fails.
 *
 * @param ctx      the BLE context whose callback should be fired
 * @param dev_path BlueZ D-Bus object path of the device
 * @param dev_props GVariant a{sv} properties dict from org.bluez.Device1
 */
static void report_device(BleContext *ctx,
                           const gchar *dev_path,
                           GVariant    *dev_props) {
    if (ctx->scanServiceUuid != NULL
            && !device_advertises_service(dev_props, ctx->scanServiceUuid)) {
        return;
    }

    GVariant *name_v = g_variant_lookup_value(dev_props, "Name",
            G_VARIANT_TYPE_STRING);
    GVariant *rssi_v = g_variant_lookup_value(dev_props, "RSSI",
            G_VARIANT_TYPE_INT16);

    const gchar *name = (name_v != NULL)
            ? g_variant_get_string(name_v, NULL)
            : "";
    gint16 rssi = (rssi_v != NULL)
            ? g_variant_get_int16(rssi_v)
            : 0;

    JavaVM *jvm = ctx->jvm;
    JNIEnv *env = attach_thread(jvm);
    if (env != NULL) {
        /*
         * Extract manufacturer-specific advertisement data.
         * BlueZ exposes this as the "ManufacturerData" property on
         * org.bluez.Device1, whose D-Bus type is a{qv} (map from
         * uint16 company ID to a variant holding an ay byte array).
         * We flatten all entries into a single byte[] in wire order:
         * 2-byte little-endian company ID followed by the payload bytes.
         * If the property is absent, we pass an empty byte array.
         */
        jbyteArray jmfr = NULL;

        GVariant *mfr_map = g_variant_lookup_value(dev_props,
                "ManufacturerData", G_VARIANT_TYPE("a{qv}"));
        if (mfr_map != NULL) {
            GByteArray *flat = g_byte_array_new();
            GVariantIter mfr_iter;
            g_variant_iter_init(&mfr_iter, mfr_map);
            guint16   company_id;
            GVariant *data_v;
            while (g_variant_iter_next(&mfr_iter, "{qv}",
                                       &company_id, &data_v)) {
                /* Append company ID in little-endian order */
                guint8 lo = (guint8) (company_id & 0xFF);
                guint8 hi = (guint8) ((company_id >> 8) & 0xFF);
                g_byte_array_append(flat, &lo, 1);
                g_byte_array_append(flat, &hi, 1);
                /*
                 * BlueZ exposes ManufacturerData as a{qv} where each value
                 * variant wraps an ay byte array.  g_variant_iter_next with
                 * format "{qv}" already unwraps the outer variant layer and
                 * gives us data_v as a GVariant* of type ay directly.
                 * Do NOT call g_variant_get_variant() — data_v is already ay.
                 */
                gsize payload_len = 0;
                const guint8 *payload = g_variant_get_fixed_array(
                        data_v, &payload_len, sizeof(guint8));
                if (payload != NULL && payload_len > 0) {
                    g_byte_array_append(flat, payload, (guint) payload_len);
                }
                g_variant_unref(data_v);
            }
            jmfr = (*env)->NewByteArray(env, (jsize) flat->len);
            if (jmfr != NULL && flat->len > 0) {
                (*env)->SetByteArrayRegion(env, jmfr, 0,
                        (jsize) flat->len, (const jbyte *) flat->data);
            }
            g_byte_array_free(flat, TRUE);
            g_variant_unref(mfr_map);
        } else {
            jmfr = (*env)->NewByteArray(env, 0);
        }

        jstring jpath = (*env)->NewStringUTF(env, dev_path);
        jstring jname = (*env)->NewStringUTF(env, name);
        (*env)->CallVoidMethod(env, ctx->callbacks,
                ctx->onDeviceFoundMid,
                jpath, jname, (jint) rssi, jmfr);
        if (jpath != NULL) { (*env)->DeleteLocalRef(env, jpath); }
        if (jname != NULL) { (*env)->DeleteLocalRef(env, jname); }
        if (jmfr  != NULL) { (*env)->DeleteLocalRef(env, jmfr);  }
        detach_thread(jvm);
    }

    if (name_v != NULL) { g_variant_unref(name_v); }
    if (rssi_v != NULL) { g_variant_unref(rssi_v); }
}

/**
 * Walks the BlueZ object tree via GetManagedObjects and reports every
 * org.bluez.Device1 object that is already known to BlueZ and currently
 * seen by a discovery (RSSI property present).
 *
 * Must be called from the GLib main-loop thread.
 *
 * @param ctx the BLE context
 */
static void emit_cached_devices(BleContext *ctx) {
    GError   *err   = NULL;
    GVariant *reply = g_dbus_connection_call_sync(
            ctx->bus,
            BLUEZ_BUS_NAME,
            "/",
            DBUS_OM_IFACE,
            "GetManagedObjects",
            NULL,
            G_VARIANT_TYPE("(a{oa{sa{sv}}})"),
            G_DBUS_CALL_FLAGS_NONE,
            -1,
            NULL,
            &err);

    if (err != NULL) {
        fprintf(stderr, "[BLE] emit_cached_devices: GetManagedObjects failed: %s\n",
                err->message);
        g_error_free(err);
        return;
    }

    GVariant    *objects  = g_variant_get_child_value(reply, 0);
    GVariantIter obj_iter;
    g_variant_iter_init(&obj_iter, objects);

    const gchar *obj_path;
    GVariant    *iface_dict;

    while (g_variant_iter_next(&obj_iter, "{&o@a{sa{sv}}}", &obj_path, &iface_dict)) {
        GVariant *dev_props = g_variant_lookup_value(
                iface_dict, BLUEZ_DEVICE_IFACE, G_VARIANT_TYPE("a{sv}"));
        if (dev_props != NULL) {
            /*
             * BlueZ keeps every device it has ever seen in its object tree,
             * including devices that are now switched off.  The RSSI property
             * is only present while the device is being seen by an ongoing
             * discovery (BlueZ invalidates it when discovery stops), so only
             * those cached devices are reported here.  The others are reported
             * by on_device_properties_changed when they advertise again.
             */
            GVariant *rssi_v = g_variant_lookup_value(dev_props, "RSSI",
                    G_VARIANT_TYPE_INT16);
            if (rssi_v != NULL) {
                report_device(ctx, obj_path, dev_props);
                g_variant_unref(rssi_v);
            }
            g_variant_unref(dev_props);
        }
        g_variant_unref(iface_dict);
    }

    g_variant_unref(objects);
    g_variant_unref(reply);
}

/* ──────────────────────────────────────────────────────────────────────────
   InterfacesAdded signal handler — device discovery
   ────────────────────────────────────────────────────────────────────────── */

/**
 * Callback invoked by GDBus when a new D-Bus object is added while scanning.
 * If the object implements org.bluez.Device1, calls
 * LinuxBleNativeCallbacks.onDeviceFound() on the Java side.
 *
 * Runs on the GLib main-loop thread.
 *
 * D-Bus signal: org.freedesktop.DBus.ObjectManager.InterfacesAdded
 * Sender:       org.bluez
 * Signal body:  (oa{sa{sv}})  object_path, interfaces_and_props
 *
 * @param connection   D-Bus connection (unused)
 * @param sender_name  sender bus name (unused)
 * @param object_path  unused (path is inside parameters)
 * @param interface_name interface (unused)
 * @param signal_name  signal name (unused)
 * @param parameters   GVariant tuple (oa{sa{sv}})
 * @param user_data    pointer to BleContext
 */
static void on_interfaces_added(GDBusConnection  *connection,
                                const gchar      *sender_name,
                                const gchar      *object_path,
                                const gchar      *interface_name,
                                const gchar      *signal_name,
                                GVariant         *parameters,
                                gpointer          user_data) {
    (void) connection;
    (void) sender_name;
    (void) object_path;
    (void) interface_name;
    (void) signal_name;

    BleContext *ctx = (BleContext *) user_data;

    GVariant *path_v      = g_variant_get_child_value(parameters, 0);
    GVariant *ifaces_dict = g_variant_get_child_value(parameters, 1);

    const gchar *dev_path = g_variant_get_string(path_v, NULL);

    GVariant *dev_props = g_variant_lookup_value(ifaces_dict,
            BLUEZ_DEVICE_IFACE, G_VARIANT_TYPE("a{sv}"));
    if (dev_props != NULL) {
        report_device(ctx, dev_path, dev_props);
        g_variant_unref(dev_props);
    }

    g_variant_unref(path_v);
    g_variant_unref(ifaces_dict);
}

/* ──────────────────────────────────────────────────────────────────────────
   PropertiesChanged on Device1 — advertisements of already-known devices
   ────────────────────────────────────────────────────────────────────────── */

/**
 * Callback invoked by GDBus when the properties of an org.bluez.Device1
 * object change while scanning.
 *
 * BlueZ emits InterfacesAdded only for devices that are new to its object
 * tree.  When a device it already knows advertises again, it updates the
 * RSSI, ManufacturerData and/or UUIDs properties of the existing object
 * instead (UUIDs also changes when a scan response adds a service UUID).
 * This handler reports such a device by reading all its Device1 properties
 * (org.freedesktop.DBus.Properties.GetAll) and calling report_device().
 *
 * Runs on the GLib main-loop thread.
 *
 * D-Bus signal: org.freedesktop.DBus.Properties.PropertiesChanged
 * Sender:       org.bluez
 * arg0:         org.bluez.Device1
 * Signal body:  (sa{sv}as)  interface, changed_props, invalidated
 *
 * @param connection     D-Bus connection used for the GetAll call
 * @param sender_name    sender bus name (unused)
 * @param object_path    D-Bus object path of the device
 * @param interface_name interface (unused)
 * @param signal_name    signal name (unused)
 * @param parameters     GVariant tuple (sa{sv}as)
 * @param user_data      pointer to BleContext
 */
static void on_device_properties_changed(GDBusConnection  *connection,
                                         const gchar      *sender_name,
                                         const gchar      *object_path,
                                         const gchar      *interface_name,
                                         const gchar      *signal_name,
                                         GVariant         *parameters,
                                         gpointer          user_data) {
    (void) sender_name;
    (void) interface_name;
    (void) signal_name;

    BleContext *ctx = (BleContext *) user_data;
    if (!ctx->scanning) {
        return;
    }

    GVariant *changed_props = g_variant_get_child_value(parameters, 1);
    GVariant *rssi_v = g_variant_lookup_value(changed_props, "RSSI",
            G_VARIANT_TYPE_INT16);
    GVariant *mfr_v  = g_variant_lookup_value(changed_props,
            "ManufacturerData", NULL);
    GVariant *uuids_v = g_variant_lookup_value(changed_props, "UUIDs", NULL);
    const gboolean advertised = rssi_v != NULL || mfr_v != NULL || uuids_v != NULL;
    if (rssi_v  != NULL) { g_variant_unref(rssi_v);  }
    if (mfr_v   != NULL) { g_variant_unref(mfr_v);   }
    if (uuids_v != NULL) { g_variant_unref(uuids_v); }
    g_variant_unref(changed_props);
    if (!advertised) {
        return;
    }

    GError   *err   = NULL;
    GVariant *reply = g_dbus_connection_call_sync(
            connection,
            BLUEZ_BUS_NAME,
            object_path,
            DBUS_PROPS_IFACE,
            "GetAll",
            g_variant_new("(s)", BLUEZ_DEVICE_IFACE),
            G_VARIANT_TYPE("(a{sv})"),
            G_DBUS_CALL_FLAGS_NONE,
            -1,
            NULL,
            &err);
    if (err != NULL) {
        fprintf(stderr, "[BLE] on_device_properties_changed: GetAll(%s) failed: %s\n",
                object_path, err->message);
        g_error_free(err);
        return;
    }

    GVariant *dev_props = g_variant_get_child_value(reply, 0);
    report_device(ctx, object_path, dev_props);
    g_variant_unref(dev_props);
    g_variant_unref(reply);
}

/* ──────────────────────────────────────────────────────────────────────────
   GLib main-loop thread entry
   ────────────────────────────────────────────────────────────────────────── */

/**
 * Entry point for the GLib main-loop thread.
 *
 * Opens the D-Bus system-bus connection from this thread so that it is
 * bound to ctx->mainCtx.  GDBus dispatches all signals — including
 * PropertiesChanged — through the GMainContext that was the thread-default
 * when the connection was created.
 *
 * All D-Bus method calls from JNI entry points are dispatched here via
 * g_main_context_invoke_full() to avoid cross-context deadlocks.
 *
 * @param data pointer to BleContext
 * @return NULL
 */
static gpointer run_main_loop(gpointer data) {
    BleContext *ctx = (BleContext *) data;

    /* Push our dedicated context as the thread-default so that g_bus_get_sync
     * and all subsequent D-Bus signal subscriptions use it. */
    g_main_context_push_thread_default(ctx->mainCtx);

    /* Open the D-Bus system-bus connection here, on the loop thread, so that
     * GDBus binds it to ctx->mainCtx for signal dispatch. */
    GError *bus_err = NULL;
    ctx->bus = g_bus_get_sync(G_BUS_TYPE_SYSTEM, NULL, &bus_err);

    g_mutex_lock(&ctx->initMutex);
    if (bus_err != NULL) {
        fprintf(stderr, "[BLE] Failed to connect to D-Bus system bus: %s\n",
                bus_err->message);
        g_error_free(bus_err);
        ctx->initError = TRUE;
    }
    ctx->initDone = TRUE;
    g_cond_signal(&ctx->initCond);
    g_mutex_unlock(&ctx->initMutex);

    if (ctx->bus != NULL) {
        g_main_loop_run(ctx->loop);
    }

    g_main_context_pop_thread_default(ctx->mainCtx);
    return NULL;
}

/* ──────────────────────────────────────────────────────────────────────────
   Work items dispatched to the GLib main-loop thread
   ────────────────────────────────────────────────────────────────────────── */

/* — StartScan ——————————————————————————————————————————————————————————— */

typedef struct StartScanData {
    BleContext *ctx;
    gchar      *serviceUuid;  /* normalised filter (ownership moves to ctx), or NULL */
    gboolean    ok;
} StartScanData;

static gboolean do_start_scan(gpointer user_data) {
    InvokeEnv    *env  = (InvokeEnv *) user_data;
    StartScanData *d   = (StartScanData *) env->data;
    BleContext   *ctx  = d->ctx;

    g_free(ctx->scanServiceUuid);
    ctx->scanServiceUuid = d->serviceUuid;
    d->serviceUuid = NULL;

    ctx->ifaceAddedSub = g_dbus_connection_signal_subscribe(
            ctx->bus,
            BLUEZ_BUS_NAME,
            DBUS_OM_IFACE,
            "InterfacesAdded",
            NULL,
            NULL,
            G_DBUS_SIGNAL_FLAGS_NONE,
            on_interfaces_added,
            ctx,
            NULL);

    ctx->devPropsSub = g_dbus_connection_signal_subscribe(
            ctx->bus,
            BLUEZ_BUS_NAME,
            DBUS_PROPS_IFACE,
            "PropertiesChanged",
            NULL,
            BLUEZ_DEVICE_IFACE,
            G_DBUS_SIGNAL_FLAGS_NONE,
            on_device_properties_changed,
            ctx,
            NULL);

    /*
     * Restrict discovery to LE and ask BlueZ to report every advertisement
     * (DuplicateData).  Without this filter BlueZ runs an interleaved
     * BR/EDR + LE discovery with duplicate filtering, and a device whose
     * manufacturer data travels in the scan response (e.g. the SBrick) is
     * announced by InterfacesAdded without ManufacturerData and then never
     * updated for the rest of the scan.
     *
     * D-Bus method: org.bluez.Adapter1.SetDiscoveryFilter(a{sv})
     * A failure is not fatal: discovery still works, only less reliably.
     */
    GError *filter_err = NULL;
    GVariantBuilder filter;
    g_variant_builder_init(&filter, G_VARIANT_TYPE("a{sv}"));
    g_variant_builder_add(&filter, "{sv}", "Transport",
            g_variant_new_string("le"));
    g_variant_builder_add(&filter, "{sv}", "DuplicateData",
            g_variant_new_boolean(TRUE));
    g_dbus_connection_call_sync(
            ctx->bus, BLUEZ_BUS_NAME, BLUEZ_ADAPTER_PATH,
            BLUEZ_ADAPTER_IFACE, "SetDiscoveryFilter",
            g_variant_new("(a{sv})", &filter), NULL,
            G_DBUS_CALL_FLAGS_NONE, -1, NULL, &filter_err);
    if (filter_err != NULL) {
        fprintf(stderr, "[BLE] SetDiscoveryFilter failed: %s\n",
                filter_err->message);
        g_error_free(filter_err);
    }

    GError *err = NULL;
    g_dbus_connection_call_sync(
            ctx->bus, BLUEZ_BUS_NAME, BLUEZ_ADAPTER_PATH,
            BLUEZ_ADAPTER_IFACE, "StartDiscovery",
            NULL, NULL, G_DBUS_CALL_FLAGS_NONE, -1, NULL, &err);

    if (err != NULL) {
        fprintf(stderr, "[BLE] StartDiscovery failed: %s\n", err->message);
        g_error_free(err);
        d->ok = FALSE;
    } else {
        ctx->scanning = TRUE;
        d->ok = TRUE;
        /*
         * BlueZ only emits InterfacesAdded for genuinely new D-Bus objects.
         * Devices already in the BlueZ object tree will never trigger it.
         * Walk the current tree and report every cached Device1 immediately.
         */
        emit_cached_devices(ctx);
    }

    invoke_env_signal(env);
    return G_SOURCE_REMOVE;
}

/* — StopScan ———————————————————————————————————————————————————————————— */

static gboolean do_stop_scan(gpointer user_data) {
    InvokeEnv  *env = (InvokeEnv *) user_data;
    BleContext *ctx = (BleContext *) env->data;

    if (ctx->ifaceAddedSub != 0) {
        g_dbus_connection_signal_unsubscribe(ctx->bus, ctx->ifaceAddedSub);
        ctx->ifaceAddedSub = 0;
    }
    if (ctx->devPropsSub != 0) {
        g_dbus_connection_signal_unsubscribe(ctx->bus, ctx->devPropsSub);
        ctx->devPropsSub = 0;
    }

    GError *err = NULL;
    g_dbus_connection_call_sync(
            ctx->bus, BLUEZ_BUS_NAME, BLUEZ_ADAPTER_PATH,
            BLUEZ_ADAPTER_IFACE, "StopDiscovery",
            NULL, NULL, G_DBUS_CALL_FLAGS_NONE, -1, NULL, &err);
    if (err != NULL) { g_error_free(err); }
    ctx->scanning = FALSE;
    g_free(ctx->scanServiceUuid);
    ctx->scanServiceUuid = NULL;

    invoke_env_signal(env);
    return G_SOURCE_REMOVE;
}

/* — Connect ————————————————————————————————————————————————————————————— */

/**
 * State passed through the ServicesResolved wait machinery.
 * Allocated on the stack of do_connect_step2; the subscription callback
 * signals the cond when ServicesResolved flips to TRUE.
 */
typedef struct ServicesResolvedWait {
    GMutex   mutex;
    GCond    cond;
    gboolean resolved;
} ServicesResolvedWait;

/**
 * Signal handler for org.freedesktop.DBus.Properties.PropertiesChanged on
 * the device object.  Wakes the waiter when ServicesResolved becomes TRUE.
 *
 * Runs on the GLib main-loop thread.
 */
static void on_services_resolved(GDBusConnection  *connection,
                                 const gchar      *sender_name,
                                 const gchar      *object_path,
                                 const gchar      *interface_name,
                                 const gchar      *signal_name,
                                 GVariant         *parameters,
                                 gpointer          user_data) {
    (void) connection;
    (void) sender_name;
    (void) object_path;
    (void) interface_name;
    (void) signal_name;

    ServicesResolvedWait *w = (ServicesResolvedWait *) user_data;

    GVariant *iface_v       = g_variant_get_child_value(parameters, 0);
    GVariant *changed_props = g_variant_get_child_value(parameters, 1);

    const gchar *iface = g_variant_get_string(iface_v, NULL);
    if (g_str_equal(iface, BLUEZ_DEVICE_IFACE)) {
        GVariant *sr_v = g_variant_lookup_value(changed_props,
                "ServicesResolved", G_VARIANT_TYPE_BOOLEAN);
        if (sr_v != NULL) {
            if (g_variant_get_boolean(sr_v)) {
                g_mutex_lock(&w->mutex);
                w->resolved = TRUE;
                g_cond_signal(&w->cond);
                g_mutex_unlock(&w->mutex);
            }
            g_variant_unref(sr_v);
        }
    }

    g_variant_unref(iface_v);
    g_variant_unref(changed_props);
}

/**
 * Checks whether ServicesResolved is already TRUE on the device object by
 * reading the property synchronously.  Must be called from the GLib thread.
 *
 * @param ctx        the BLE context
 * @param devicePath BlueZ D-Bus object path of the device
 * @return TRUE if ServicesResolved is already TRUE, FALSE otherwise
 */
static gboolean check_services_resolved(BleContext *ctx, const char *devicePath) {
    GError   *err   = NULL;
    GVariant *reply = g_dbus_connection_call_sync(
            ctx->bus, BLUEZ_BUS_NAME, devicePath,
            DBUS_PROPS_IFACE, "Get",
            g_variant_new("(ss)", BLUEZ_DEVICE_IFACE, "ServicesResolved"),
            G_VARIANT_TYPE("(v)"),
            G_DBUS_CALL_FLAGS_NONE, -1, NULL, &err);

    if (err != NULL) {
        g_error_free(err);
        return FALSE;
    }

    GVariant *outer = g_variant_get_child_value(reply, 0);
    GVariant *inner = g_variant_get_variant(outer);
    gboolean result = g_variant_get_boolean(inner);
    g_variant_unref(inner);
    g_variant_unref(outer);
    g_variant_unref(reply);
    return result;
}

typedef struct ConnectData {
    BleContext           *ctx;
    const char           *devicePath;
    BleConnectionContext *result;   /* NULL on failure */
} ConnectData;

/*
 * do_connect runs entirely on the GLib main-loop thread (posted via
 * g_main_context_invoke_full).  It:
 *   1. Calls org.bluez.Device1.Connect (blocking, 30 s timeout).
 *   2. Subscribes to PropertiesChanged on the device to watch ServicesResolved.
 *   3. Checks ServicesResolved immediately (may already be TRUE on reconnect).
 *   4. If not yet resolved, iterates ctx->mainCtx manually (releasing it to
 *      signal handlers) until ServicesResolved fires or 30 s elapse.
 *   5. Unsubscribes the watcher and calls discover_characteristics.
 *
 * Manual context iteration (step 4) is safe here because do_connect is itself
 * a G_SOURCE_REMOVE callback — the GLib main loop is not re-entered; we drive
 * it manually from inside the callback.
 */
static gboolean do_connect(gpointer user_data) {
    InvokeEnv   *env = (InvokeEnv *) user_data;
    ConnectData  *d  = (ConnectData *) env->data;

    /* Step 1 — Connect */
    GError *err = NULL;
    g_dbus_connection_call_sync(
            d->ctx->bus, BLUEZ_BUS_NAME, d->devicePath,
            BLUEZ_DEVICE_IFACE, "Connect",
            NULL, NULL, G_DBUS_CALL_FLAGS_NONE, 30000, NULL, &err);

    if (err != NULL) {
        /*
         * org.bluez.Error.AlreadyConnected is returned when the kernel / BlueZ
         * already holds a BLE connection to this device (e.g. after a previous
         * test run that did not disconnect cleanly).  This is not an error from
         * our perspective: the device is reachable and ServicesResolved will be
         * (or will become) TRUE.  Log a notice and continue to the
         * ServicesResolved wait so that discover_characteristics runs normally.
         */
        if (g_str_has_suffix(err->message, "org.bluez.Error.AlreadyConnected")) {
            fprintf(stderr, "[BLE] Connect to %s: already connected — continuing\n",
                    d->devicePath);
            g_error_free(err);
        } else {
            fprintf(stderr, "[BLE] Connect to %s failed: %s\n",
                    d->devicePath, err->message);
            g_error_free(err);
            d->result = NULL;
            invoke_env_signal(env);
            return G_SOURCE_REMOVE;
        }
    }

    /* Step 2 — Subscribe to PropertiesChanged to watch ServicesResolved */
    ServicesResolvedWait w;
    g_mutex_init(&w.mutex);
    g_cond_init(&w.cond);
    w.resolved = FALSE;

    guint sub_id = g_dbus_connection_signal_subscribe(
            d->ctx->bus, BLUEZ_BUS_NAME,
            DBUS_PROPS_IFACE, "PropertiesChanged",
            d->devicePath, NULL,
            G_DBUS_SIGNAL_FLAGS_NONE,
            on_services_resolved, &w, NULL);

    /* Step 3 — Check if already resolved (reconnect case) */
    if (!check_services_resolved(d->ctx, d->devicePath)) {
        /*
         * Step 4 — Drive the GLib main context manually until ServicesResolved
         * fires or a 30-second deadline elapses.
         *
         * g_main_context_iteration(ctx->mainCtx, TRUE) blocks until the next
         * event is ready on our dedicated context (not the default one), then
         * dispatches it.  This allows the PropertiesChanged signal delivery
         * (on_services_resolved) to run and signal w.cond.  After each
         * iteration we check w.resolved under the mutex.
         *
         * Using may_block=TRUE is safe here because we are inside a
         * G_SOURCE_REMOVE callback that was already dispatched; re-entering
         * the context through iteration is explicitly supported by GLib.
         */
        gint64 deadline = g_get_monotonic_time() + 30LL * G_TIME_SPAN_SECOND;
        g_mutex_lock(&w.mutex);
        while (!w.resolved) {
            if (g_get_monotonic_time() >= deadline) {
                fprintf(stderr, "[BLE] ServicesResolved timeout for %s\n",
                        d->devicePath);
                break;
            }
            g_mutex_unlock(&w.mutex);
            g_main_context_iteration(d->ctx->mainCtx, TRUE);
            g_mutex_lock(&w.mutex);
        }
        g_mutex_unlock(&w.mutex);
    }

    /* Step 5 — Unsubscribe watcher */
    g_dbus_connection_signal_unsubscribe(d->ctx->bus, sub_id);
    g_mutex_clear(&w.mutex);
    g_cond_clear(&w.cond);

    /* Step 6 — Discover characteristics and build connection context */
    BleConnectionContext *conn = g_new0(BleConnectionContext, 1);
    conn->devicePath = g_strdup(d->devicePath);
    conn->ctx        = d->ctx;
    conn->charPaths  = g_hash_table_new_full(char_key_hash, char_key_equal,
            char_key_free, char_entry_free);
    conn->notifySubs = g_hash_table_new_full(g_str_hash, g_str_equal,
            g_free, NULL);
    conn->selfPtr    = (jlong) (intptr_t) conn;
    discover_characteristics(conn);

    if (g_hash_table_size(conn->charPaths) == 0) {
        fprintf(stderr, "[BLE] No characteristics discovered for %s\n",
                d->devicePath);
    } else {
        fprintf(stderr, "[BLE] Discovered %u characteristic(s) for %s\n",
                g_hash_table_size(conn->charPaths), d->devicePath);
    }

    d->result = conn;

    invoke_env_signal(env);
    return G_SOURCE_REMOVE;
}

/* — Disconnect —————————————————————————————————————————————————————————— */

typedef struct DisconnectData {
    BleContext           *ctx;
    BleConnectionContext *conn;
} DisconnectData;

static gboolean do_disconnect(gpointer user_data) {
    InvokeEnv      *env = (InvokeEnv *) user_data;
    DisconnectData  *d  = (DisconnectData *) env->data;

    /* Unsubscribe all notification signal subscriptions */
    GHashTableIter it;
    gpointer key_ptr, val_ptr;
    g_hash_table_iter_init(&it, d->conn->notifySubs);
    while (g_hash_table_iter_next(&it, &key_ptr, &val_ptr)) {
        guint sub_id = GPOINTER_TO_UINT(val_ptr);
        g_dbus_connection_signal_unsubscribe(d->ctx->bus, sub_id);
    }

    GError *err = NULL;
    g_dbus_connection_call_sync(
            d->ctx->bus, BLUEZ_BUS_NAME, d->conn->devicePath,
            BLUEZ_DEVICE_IFACE, "Disconnect",
            NULL, NULL, G_DBUS_CALL_FLAGS_NONE, -1, NULL, &err);
    if (err != NULL) { g_error_free(err); }

    g_hash_table_destroy(d->conn->charPaths);
    g_hash_table_destroy(d->conn->notifySubs);
    g_free(d->conn->devicePath);
    g_free(d->conn);

    invoke_env_signal(env);
    return G_SOURCE_REMOVE;
}

/* — WriteValue (with or without response) ——————————————————————————————— */

typedef struct WriteData {
    BleConnectionContext *conn;
    gchar                *charPath;              /* heap copy; freed here */
    const gchar          *writeType;             /* "command" or "request" */
    GVariant             *payload;               /* floating → consumed by call */
    gchar                *error;                 /* BlueZ error message, or NULL */
} WriteData;

static gboolean do_write(gpointer user_data) {
    InvokeEnv *env = (InvokeEnv *) user_data;
    WriteData  *d  = (WriteData *) env->data;

    /*
     * WriteValue signature: WriteValue(ay value, a{sv} options)
     *
     * The "type" option controls the ATT-layer write PDU:
     *   "command"  — ATT Write Command (opcode 0x52, write-without-response)
     *   "request"  — ATT Write Request (opcode 0x12, confirmed write); the
     *                call returns once the peripheral has acknowledged it
     *
     * The type is chosen by the JNI entry point (see write_characteristic).
     */
    const gchar *write_type = d->writeType;

    GVariantBuilder opts_builder;
    g_variant_builder_init(&opts_builder, G_VARIANT_TYPE("a{sv}"));
    g_variant_builder_add(&opts_builder, "{sv}", "type",
            g_variant_new_string(write_type));
    GVariant *opts = g_variant_builder_end(&opts_builder);

    GError *err = NULL;
    g_dbus_connection_call_sync(
            d->conn->ctx->bus, BLUEZ_BUS_NAME, d->charPath,
            BLUEZ_GATT_CHAR_IFACE, "WriteValue",
            g_variant_new("(@ay@a{sv})", d->payload, opts),
            NULL, G_DBUS_CALL_FLAGS_NONE, -1, NULL, &err);
    if (err != NULL) {
        d->error = g_strdup_printf("WriteValue (%s) on %s failed: %s",
                write_type, d->charPath, err->message);
        g_error_free(err);
    }

    g_free(d->charPath);
    invoke_env_signal(env);
    return G_SOURCE_REMOVE;
}

/* — ReadCharacteristic —————————————————————————————————————————————————— */

typedef struct ReadData {
    BleConnectionContext *conn;
    gchar                *charPath;   /* heap copy; freed here */
    GByteArray           *result;     /* heap-allocated; caller frees        */
    gchar                *error;      /* BlueZ error message, or NULL        */
} ReadData;

static gboolean do_read(gpointer user_data) {
    InvokeEnv *env = (InvokeEnv *) user_data;
    ReadData   *d  = (ReadData *) env->data;

    /*
     * ReadValue signature: ReadValue(a{sv} options) → ay
     * Pass an empty options dict.  Build it as a concrete GVariant* and
     * pass it via @a{sv} so there is no ambiguity in argument parsing.
     */
    GVariantBuilder opts_builder;
    g_variant_builder_init(&opts_builder, G_VARIANT_TYPE("a{sv}"));
    GVariant *opts = g_variant_builder_end(&opts_builder);

    GError   *err   = NULL;
    GVariant *reply = g_dbus_connection_call_sync(
            d->conn->ctx->bus, BLUEZ_BUS_NAME, d->charPath,
            BLUEZ_GATT_CHAR_IFACE, "ReadValue",
            g_variant_new("(@a{sv})", opts),
            G_VARIANT_TYPE("(ay)"),
            G_DBUS_CALL_FLAGS_NONE, -1, NULL, &err);

    if (err != NULL) {
        d->error = g_strdup_printf("ReadValue on %s failed: %s", d->charPath, err->message);
        g_error_free(err);
        d->result = NULL;
    } else {
        GVariant *bytes_v = g_variant_get_child_value(reply, 0);
        gsize len = 0;
        const guint8 *raw = g_variant_get_fixed_array(bytes_v, &len, sizeof(guint8));
        d->result = g_byte_array_new();
        if (raw != NULL && len > 0) {
            g_byte_array_append(d->result, raw, (guint) len);
        }
        g_variant_unref(bytes_v);
        g_variant_unref(reply);
    }

    g_free(d->charPath);
    invoke_env_signal(env);
    return G_SOURCE_REMOVE;
}

/* — SetNotify ——————————————————————————————————————————————————————————— */

typedef struct SetNotifyData {
    BleConnectionContext *conn;
    gchar                *charPath;   /* heap copy; freed here */
    gboolean              enable;
} SetNotifyData;

static gboolean do_set_notify(gpointer user_data) {
    InvokeEnv     *env = (InvokeEnv *) user_data;
    SetNotifyData  *d  = (SetNotifyData *) env->data;

    if (d->enable) {
        guint sub_id = g_dbus_connection_signal_subscribe(
                d->conn->ctx->bus, BLUEZ_BUS_NAME,
                DBUS_PROPS_IFACE, "PropertiesChanged",
                d->charPath, BLUEZ_GATT_CHAR_IFACE,
                G_DBUS_SIGNAL_FLAGS_NONE,
                on_properties_changed, d->conn, NULL);
        g_hash_table_insert(d->conn->notifySubs,
                g_strdup(d->charPath), GUINT_TO_POINTER(sub_id));

        GError *err = NULL;
        g_dbus_connection_call_sync(
                d->conn->ctx->bus, BLUEZ_BUS_NAME, d->charPath,
                BLUEZ_GATT_CHAR_IFACE, "StartNotify",
                NULL, NULL, G_DBUS_CALL_FLAGS_NONE, -1, NULL, &err);
        if (err != NULL) { g_error_free(err); }
    } else {
        gpointer sub_ptr = g_hash_table_lookup(d->conn->notifySubs, d->charPath);
        if (sub_ptr != NULL) {
            guint sub_id = GPOINTER_TO_UINT(sub_ptr);
            g_dbus_connection_signal_unsubscribe(d->conn->ctx->bus, sub_id);
            g_hash_table_remove(d->conn->notifySubs, d->charPath);
        }

        GError *err = NULL;
        g_dbus_connection_call_sync(
                d->conn->ctx->bus, BLUEZ_BUS_NAME, d->charPath,
                BLUEZ_GATT_CHAR_IFACE, "StopNotify",
                NULL, NULL, G_DBUS_CALL_FLAGS_NONE, -1, NULL, &err);
        if (err != NULL) { g_error_free(err); }
    }

    g_free(d->charPath);
    invoke_env_signal(env);
    return G_SOURCE_REMOVE;
}

/* ──────────────────────────────────────────────────────────────────────────
   JNI — nativeInit
   ────────────────────────────────────────────────────────────────────────── */

JNIEXPORT jlong JNICALL
Java_ch_varani_bricks_ble_impl_linux_LinuxJniNativeBridge_nativeInit(
        JNIEnv *env, jobject obj, jobject callbacks) {
    (void) obj;

    BleContext *ctx = g_new0(BleContext, 1);

    /* Cache the JavaVM */
    (*env)->GetJavaVM(env, &ctx->jvm);

    /* Store a global reference to the callbacks object */
    ctx->callbacks = (*env)->NewGlobalRef(env, callbacks);

    /* Look up the two callback method IDs */
    jclass cbClass = (*env)->GetObjectClass(env, callbacks);
    ctx->onDeviceFoundMid = (*env)->GetMethodID(env, cbClass,
            "onDeviceFound",
            "(Ljava/lang/String;Ljava/lang/String;I[B)V");
    ctx->onNotificationMid = (*env)->GetMethodID(env, cbClass,
            "onNotification",
            "(JLjava/lang/String;Ljava/lang/String;[B)V");

    /*
     * Create a dedicated GMainContext and GMainLoop for the loop thread.
     * The D-Bus connection will be opened from the loop thread (run_main_loop)
     * so that GDBus binds it to this context and dispatches all signals there.
     * All D-Bus method calls are posted to this context via
     * g_main_context_invoke_full() to avoid cross-context deadlocks.
     */
    ctx->mainCtx = g_main_context_new();
    ctx->loop    = g_main_loop_new(ctx->mainCtx, FALSE);

    /* Initialise synchronisation primitives */
    g_mutex_init(&ctx->initMutex);
    g_cond_init(&ctx->initCond);
    ctx->initDone  = FALSE;
    ctx->initError = FALSE;

    /* Start the GLib main-loop thread */
    ctx->loopThread = g_thread_new("ble-linux-glib", run_main_loop, ctx);

    /* Wait for the loop to be running (or to have failed) */
    g_mutex_lock(&ctx->initMutex);
    while (!ctx->initDone) {
        g_cond_wait(&ctx->initCond, &ctx->initMutex);
    }
    g_mutex_unlock(&ctx->initMutex);

    if (ctx->initError) {
        /* Bus connection failed — clean up and return 0 to Java */
        g_main_loop_quit(ctx->loop);
        g_thread_join(ctx->loopThread);
        g_main_loop_unref(ctx->loop);
        g_main_context_unref(ctx->mainCtx);
        g_mutex_clear(&ctx->initMutex);
        g_cond_clear(&ctx->initCond);
        (*env)->DeleteGlobalRef(env, ctx->callbacks);
        g_free(ctx);
        return 0L;
    }

    return (jlong) (intptr_t) ctx;
}

/* ──────────────────────────────────────────────────────────────────────────
   JNI — nativeStartScan
   ────────────────────────────────────────────────────────────────────────── */

JNIEXPORT void JNICALL
Java_ch_varani_bricks_ble_impl_linux_LinuxJniNativeBridge_nativeStartScan(
        JNIEnv *env, jobject obj, jlong ctxPtr, jstring serviceUuid) {
    (void) obj;

    BleContext *ctx = (BleContext *) (intptr_t) ctxPtr;
    if (ctx == NULL) { return; }

    /*
     * The service UUID filter is applied in report_device() against the
     * org.bluez.Device1 "UUIDs" property, not with Adapter1.SetDiscoveryFilter:
     * BlueZ reports property changes of every known device to every client,
     * whatever the discovery filter, so filtering at report time is needed
     * anyway.
     */
    gchar *filter = NULL;
    if (serviceUuid != NULL) {
        const char *raw = (*env)->GetStringUTFChars(env, serviceUuid, NULL);
        if (raw != NULL) {
            filter = normalize_service_uuid(raw);
            (*env)->ReleaseStringUTFChars(env, serviceUuid, raw);
        }
    }

    StartScanData d = { ctx, filter, FALSE };
    InvokeEnv inv;
    invoke_env_init(&inv, &d);
    g_main_context_invoke_full(ctx->mainCtx, G_PRIORITY_DEFAULT,
            do_start_scan, &inv, NULL);
    invoke_env_wait(&inv);
    g_free(d.serviceUuid);  /* NULL unless do_start_scan did not take it */
}

/* ──────────────────────────────────────────────────────────────────────────
   JNI — nativeStopScan
   ────────────────────────────────────────────────────────────────────────── */

JNIEXPORT void JNICALL
Java_ch_varani_bricks_ble_impl_linux_LinuxJniNativeBridge_nativeStopScan(
        JNIEnv *env, jobject obj, jlong ctxPtr) {
    (void) env;
    (void) obj;

    BleContext *ctx = (BleContext *) (intptr_t) ctxPtr;
    if (ctx == NULL || !ctx->scanning) { return; }

    InvokeEnv inv;
    invoke_env_init(&inv, ctx);
    g_main_context_invoke_full(ctx->mainCtx, G_PRIORITY_DEFAULT,
            do_stop_scan, &inv, NULL);
    invoke_env_wait(&inv);
}

/* ──────────────────────────────────────────────────────────────────────────
   JNI — nativeIsScanning
   ────────────────────────────────────────────────────────────────────────── */

JNIEXPORT jboolean JNICALL
Java_ch_varani_bricks_ble_impl_linux_LinuxJniNativeBridge_nativeIsScanning(
        JNIEnv *env, jobject obj, jlong ctxPtr) {
    (void) env;
    (void) obj;

    const BleContext *ctx = (const BleContext *) (intptr_t) ctxPtr;
    if (ctx == NULL) { return JNI_FALSE; }
    return ctx->scanning ? JNI_TRUE : JNI_FALSE;
}

/* ──────────────────────────────────────────────────────────────────────────
   JNI — nativeConnect
   ────────────────────────────────────────────────────────────────────────── */

JNIEXPORT jlong JNICALL
Java_ch_varani_bricks_ble_impl_linux_LinuxJniNativeBridge_nativeConnect(
        JNIEnv *env, jobject obj, jlong ctxPtr, jstring devicePath) {
    (void) obj;

    BleContext *ctx = (BleContext *) (intptr_t) ctxPtr;
    if (ctx == NULL || devicePath == NULL) { return 0L; }

    const char *path = (*env)->GetStringUTFChars(env, devicePath, NULL);
    if (path == NULL) { return 0L; }

    ConnectData d = { ctx, path, NULL };
    InvokeEnv inv;
    invoke_env_init(&inv, &d);
    g_main_context_invoke_full(ctx->mainCtx, G_PRIORITY_DEFAULT,
            do_connect, &inv, NULL);
    invoke_env_wait(&inv);

    (*env)->ReleaseStringUTFChars(env, devicePath, path);

    return (d.result != NULL) ? d.result->selfPtr : 0L;
}

/* ──────────────────────────────────────────────────────────────────────────
   JNI — nativeDisconnect
   ────────────────────────────────────────────────────────────────────────── */

JNIEXPORT void JNICALL
Java_ch_varani_bricks_ble_impl_linux_LinuxJniNativeBridge_nativeDisconnect(
        JNIEnv *env, jobject obj, jlong ctxPtr, jlong connectionPtr) {
    (void) obj;
    (void) env;

    BleContext           *ctx  = (BleContext *) (intptr_t) ctxPtr;
    BleConnectionContext *conn = (BleConnectionContext *) (intptr_t) connectionPtr;
    if (ctx == NULL || conn == NULL) { return; }

    DisconnectData d = { ctx, conn };
    InvokeEnv inv;
    invoke_env_init(&inv, &d);
    g_main_context_invoke_full(ctx->mainCtx, G_PRIORITY_DEFAULT,
            do_disconnect, &inv, NULL);
    invoke_env_wait(&inv);
}

/* ──────────────────────────────────────────────────────────────────────────
   JNI — nativeHasCharacteristic
   ────────────────────────────────────────────────────────────────────────── */

JNIEXPORT jboolean JNICALL
Java_ch_varani_bricks_ble_impl_linux_LinuxJniNativeBridge_nativeHasCharacteristic(
        JNIEnv *env, jobject obj, jlong connectionPtr,
        jstring serviceUuid, jstring characteristicUuid) {
    (void) obj;

    BleConnectionContext *conn = (BleConnectionContext *) (intptr_t) connectionPtr;
    if (conn == NULL || serviceUuid == NULL || characteristicUuid == NULL) { return JNI_FALSE; }

    const char *svc_uuid  = (*env)->GetStringUTFChars(env, serviceUuid, NULL);
    const char *char_uuid = (*env)->GetStringUTFChars(env, characteristicUuid, NULL);
    if (svc_uuid == NULL || char_uuid == NULL) {
        if (svc_uuid  != NULL) { (*env)->ReleaseStringUTFChars(env, serviceUuid,  svc_uuid);  }
        if (char_uuid != NULL) { (*env)->ReleaseStringUTFChars(env, characteristicUuid, char_uuid); }
        return JNI_FALSE;
    }

    gchar *svc_lower  = g_utf8_strdown(svc_uuid,  -1);
    gchar *char_lower = g_utf8_strdown(char_uuid, -1);
    const CharEntry *entry = lookup_char_entry(conn, svc_lower, char_lower);
    g_free(svc_lower);
    g_free(char_lower);
    (*env)->ReleaseStringUTFChars(env, serviceUuid,        svc_uuid);
    (*env)->ReleaseStringUTFChars(env, characteristicUuid, char_uuid);

    /* The Java side reports a missing characteristic with a BleException. */
    return entry != NULL ? JNI_TRUE : JNI_FALSE;
}

/* ──────────────────────────────────────────────────────────────────────────
   JNI — nativeWriteWithoutResponse / nativeWriteWithResponse
   ────────────────────────────────────────────────────────────────────────── */

/**
 * Writes data to a characteristic with org.bluez.GattCharacteristic1.WriteValue
 * and throws a BleException in the calling Java thread on failure.
 *
 * withResponse == TRUE always sends an ATT Write Request ("request"), which
 * WriteValue only returns from once the peripheral has acknowledged it.
 *
 * withResponse == FALSE sends an ATT Write Command ("command") when the
 * characteristic was discovered with the "write-without-response" flag, and a
 * Write Request otherwise: sending a Write Command to a characteristic that
 * only exposes "write" produces a silent error on many hubs, which simply
 * discard the unconfirmed PDU.
 */
static void write_characteristic(JNIEnv *env, jlong connectionPtr,
        jstring serviceUuid, jstring characteristicUuid, jbyteArray data,
        gboolean withResponse) {
    BleConnectionContext *conn = (BleConnectionContext *) (intptr_t) connectionPtr;
    if (conn == NULL || data == NULL) {
        throw_ble_exception(env, conn == NULL ? "WriteValue: connection is closed"
                                              : "WriteValue: no data");
        return;
    }

    const char *svc_uuid  = (*env)->GetStringUTFChars(env, serviceUuid, NULL);
    const char *char_uuid = (*env)->GetStringUTFChars(env, characteristicUuid, NULL);
    if (svc_uuid == NULL || char_uuid == NULL) {
        if (svc_uuid  != NULL) { (*env)->ReleaseStringUTFChars(env, serviceUuid,  svc_uuid);  }
        if (char_uuid != NULL) { (*env)->ReleaseStringUTFChars(env, characteristicUuid, char_uuid); }
        return;
    }

    gchar *svc_lower  = g_utf8_strdown(svc_uuid,  -1);
    gchar *char_lower = g_utf8_strdown(char_uuid, -1);
    const CharEntry *entry = lookup_char_entry(conn, svc_lower, char_lower);
    g_free(svc_lower);
    g_free(char_lower);
    (*env)->ReleaseStringUTFChars(env, serviceUuid,        svc_uuid);
    (*env)->ReleaseStringUTFChars(env, characteristicUuid, char_uuid);

    if (entry == NULL) {
        throw_ble_exception(env, "WriteValue: characteristic not found");
        return;
    }

    jsize  len   = (*env)->GetArrayLength(env, data);
    jbyte *bytes = (*env)->GetByteArrayElements(env, data, NULL);
    GVariant *payload = g_variant_new_fixed_array(G_VARIANT_TYPE_BYTE,
            bytes, (gsize) len, sizeof(guint8));
    (*env)->ReleaseByteArrayElements(env, data, bytes, JNI_ABORT);

    const gchar *write_type = (!withResponse && entry->supportsWriteCommand) ? "command" : "request";
    WriteData wd = { conn, g_strdup(entry->dbuspath), write_type, payload, NULL };
    InvokeEnv inv;
    invoke_env_init(&inv, &wd);
    g_main_context_invoke_full(conn->ctx->mainCtx, G_PRIORITY_DEFAULT,
            do_write, &inv, NULL);
    invoke_env_wait(&inv);

    if (wd.error != NULL) {
        throw_ble_exception(env, wd.error);
        g_free(wd.error);
    }
}

JNIEXPORT void JNICALL
Java_ch_varani_bricks_ble_impl_linux_LinuxJniNativeBridge_nativeWriteWithoutResponse(
        JNIEnv *env, jobject obj, jlong connectionPtr,
        jstring serviceUuid, jstring characteristicUuid, jbyteArray data) {
    (void) obj;
    write_characteristic(env, connectionPtr, serviceUuid, characteristicUuid, data, FALSE);
}

JNIEXPORT void JNICALL
Java_ch_varani_bricks_ble_impl_linux_LinuxJniNativeBridge_nativeWriteWithResponse(
        JNIEnv *env, jobject obj, jlong connectionPtr,
        jstring serviceUuid, jstring characteristicUuid, jbyteArray data) {
    (void) obj;
    write_characteristic(env, connectionPtr, serviceUuid, characteristicUuid, data, TRUE);
}

/* ──────────────────────────────────────────────────────────────────────────
   JNI — nativeReadCharacteristic
   ────────────────────────────────────────────────────────────────────────── */

JNIEXPORT jbyteArray JNICALL
Java_ch_varani_bricks_ble_impl_linux_LinuxJniNativeBridge_nativeReadCharacteristic(
        JNIEnv *env, jobject obj, jlong connectionPtr,
        jstring serviceUuid, jstring characteristicUuid) {
    (void) obj;

    BleConnectionContext *conn = (BleConnectionContext *) (intptr_t) connectionPtr;
    if (conn == NULL) {
        throw_ble_exception(env, "ReadValue: connection is closed");
        return NULL;
    }

    const char *svc_uuid  = (*env)->GetStringUTFChars(env, serviceUuid, NULL);
    const char *char_uuid = (*env)->GetStringUTFChars(env, characteristicUuid, NULL);
    if (svc_uuid == NULL || char_uuid == NULL) {
        if (svc_uuid  != NULL) { (*env)->ReleaseStringUTFChars(env, serviceUuid,  svc_uuid);  }
        if (char_uuid != NULL) { (*env)->ReleaseStringUTFChars(env, characteristicUuid, char_uuid); }
        return NULL;
    }

    gchar *svc_lower  = g_utf8_strdown(svc_uuid,  -1);
    gchar *char_lower = g_utf8_strdown(char_uuid, -1);
    const CharEntry *entry = lookup_char_entry(conn, svc_lower, char_lower);
    g_free(svc_lower);
    g_free(char_lower);
    (*env)->ReleaseStringUTFChars(env, serviceUuid,        svc_uuid);
    (*env)->ReleaseStringUTFChars(env, characteristicUuid, char_uuid);

    if (entry == NULL) {
        throw_ble_exception(env, "ReadValue: characteristic not found");
        return NULL;
    }

    ReadData rd = { conn, g_strdup(entry->dbuspath), NULL, NULL };
    InvokeEnv inv;
    invoke_env_init(&inv, &rd);
    g_main_context_invoke_full(conn->ctx->mainCtx, G_PRIORITY_DEFAULT,
            do_read, &inv, NULL);
    invoke_env_wait(&inv);

    if (rd.error != NULL) {
        throw_ble_exception(env, rd.error);
        g_free(rd.error);
        return NULL;
    }
    if (rd.result == NULL) { return NULL; }

    jbyteArray result = (*env)->NewByteArray(env, (jsize) rd.result->len);
    if (result != NULL && rd.result->len > 0) {
        (*env)->SetByteArrayRegion(env, result, 0, (jsize) rd.result->len,
                (const jbyte *) rd.result->data);
    }
    g_byte_array_free(rd.result, TRUE);
    return result;
}

/* ──────────────────────────────────────────────────────────────────────────
   JNI — nativeSetNotify
   ────────────────────────────────────────────────────────────────────────── */

JNIEXPORT void JNICALL
Java_ch_varani_bricks_ble_impl_linux_LinuxJniNativeBridge_nativeSetNotify(
        JNIEnv *env, jobject obj, jlong connectionPtr,
        jstring serviceUuid, jstring characteristicUuid, jboolean enable) {
    (void) obj;

    BleConnectionContext *conn = (BleConnectionContext *) (intptr_t) connectionPtr;
    if (conn == NULL) { return; }

    const char *svc_uuid  = (*env)->GetStringUTFChars(env, serviceUuid, NULL);
    const char *char_uuid = (*env)->GetStringUTFChars(env, characteristicUuid, NULL);
    if (svc_uuid == NULL || char_uuid == NULL) {
        if (svc_uuid  != NULL) { (*env)->ReleaseStringUTFChars(env, serviceUuid,  svc_uuid);  }
        if (char_uuid != NULL) { (*env)->ReleaseStringUTFChars(env, characteristicUuid, char_uuid); }
        return;
    }

    gchar *svc_lower  = g_utf8_strdown(svc_uuid,  -1);
    gchar *char_lower = g_utf8_strdown(char_uuid, -1);
    const CharEntry *entry = lookup_char_entry(conn, svc_lower, char_lower);
    g_free(svc_lower);
    g_free(char_lower);
    (*env)->ReleaseStringUTFChars(env, serviceUuid,        svc_uuid);
    (*env)->ReleaseStringUTFChars(env, characteristicUuid, char_uuid);

    if (entry == NULL) { return; }

    SetNotifyData snd = { conn, g_strdup(entry->dbuspath), enable == JNI_TRUE };
    InvokeEnv inv;
    invoke_env_init(&inv, &snd);
    g_main_context_invoke_full(conn->ctx->mainCtx, G_PRIORITY_DEFAULT,
            do_set_notify, &inv, NULL);
    invoke_env_wait(&inv);
}

/* ──────────────────────────────────────────────────────────────────────────
   JNI — nativeDestroy
   ────────────────────────────────────────────────────────────────────────── */

/**
 * Quits the GLib main loop.  Dispatched on the loop thread through
 * g_main_context_invoke_full() by nativeDestroy.
 *
 * @param user_data the GMainLoop to quit
 * @return G_SOURCE_REMOVE (one-shot)
 */
static gboolean quit_main_loop(gpointer user_data) {
    g_main_loop_quit((GMainLoop *) user_data);
    return G_SOURCE_REMOVE;
}

JNIEXPORT void JNICALL
Java_ch_varani_bricks_ble_impl_linux_LinuxJniNativeBridge_nativeDestroy(
        JNIEnv *env, jobject obj, jlong ctxPtr) {
    (void) obj;

    BleContext *ctx = (BleContext *) (intptr_t) ctxPtr;
    if (ctx == NULL) { return; }

    /*
     * Stop the GLib main loop — unblocks run_main_loop().
     *
     * The quit is queued on the loop's own context instead of calling
     * g_main_loop_quit() from this thread: run_main_loop() signals initDone
     * just before entering g_main_loop_run(), and g_main_loop_run() resets the
     * loop's running flag when it starts.  A direct quit issued in that window
     * (a scanner closed right after being created) would be lost and
     * g_thread_join() below would block forever.  A queued source is only
     * dispatched once the loop is iterating, so it cannot be lost.
     */
    g_main_context_invoke_full(ctx->mainCtx, G_PRIORITY_HIGH,
            quit_main_loop, ctx->loop, NULL);

    /* Wait for the loop thread to exit */
    g_thread_join(ctx->loopThread);

    /* Unsubscribe scan signal if still active */
    if (ctx->ifaceAddedSub != 0) {
        g_dbus_connection_signal_unsubscribe(ctx->bus, ctx->ifaceAddedSub);
        ctx->ifaceAddedSub = 0;
    }
    if (ctx->devPropsSub != 0) {
        g_dbus_connection_signal_unsubscribe(ctx->bus, ctx->devPropsSub);
        ctx->devPropsSub = 0;
    }

    g_free(ctx->scanServiceUuid);
    ctx->scanServiceUuid = NULL;

    /* Release D-Bus connection */
    g_object_unref(ctx->bus);

    /* Release GLib main loop and context */
    g_main_loop_unref(ctx->loop);
    g_main_context_unref(ctx->mainCtx);

    /* Release the JNI global ref to the callbacks object */
    (*env)->DeleteGlobalRef(env, ctx->callbacks);

    /* Destroy synchronisation primitives */
    g_mutex_clear(&ctx->initMutex);
    g_cond_clear(&ctx->initCond);

    g_free(ctx);
}
