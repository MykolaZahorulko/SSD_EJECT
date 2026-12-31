package com.sharge.safeeject;

import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Sends SCSI SYNCHRONIZE CACHE (10) and START STOP UNIT over USB Mass Storage
 * Bulk-Only Transport (BOT) to cleanly shut down NVMe bridges such as Realtek RTL9210C
 * without root access.
 */
public final class ScsiSafeStop {

    public static final int REALTEK_VID = 0x0BDA;
    public static final int RTL9210_PID = 0x9210;

    public static final int MODE_MACOS_EJECT = 0; // START=0, LOEJ=1 (0x02)
    public static final int MODE_LINUX_STOP = 1;  // START=0, LOEJ=0 (0x00)
    public static final int MODE_STANDBY = 2;     // POWER CONDITION=3 (0x30)

    private static final int CBW_SIGNATURE = 0x43425355; // "USBC"
    private static final int CSW_SIGNATURE = 0x53425355; // "USBS"

    private static final int TIMEOUT_MS = 5000;
    private static final int STOP_TIMEOUT_MS = 10000;

    public interface Logger {
        void log(String message);
    }

    public static final class HeldLock {
        private final UsbDeviceConnection conn;
        private final UsbInterface iface;
        public final String deviceName;
        private boolean released = false;

        HeldLock(UsbDeviceConnection conn, UsbInterface iface, String deviceName) {
            this.conn = conn;
            this.iface = iface;
            this.deviceName = deviceName;
        }

        public synchronized void release() {
            if (released) return;
            released = true;
            try {
                conn.releaseInterface(iface);
            } catch (Exception ignored) {
            }
            try {
                conn.close();
            } catch (Exception ignored) {
            }
        }
    }

    public static final class Result {
        public final boolean success;
        public final String summary;
        public final HeldLock heldLock;

        public Result(boolean success, String summary, HeldLock heldLock) {
            this.success = success;
            this.summary = summary;
            this.heldLock = heldLock;
        }
    }

    private static final class ScsiResponse {
        final int status; // 0=OK, 1=CHECK_CONDITION, 2=PHASE_ERROR, -1=IO_ERROR
        final byte[] data;
        final String error;

        ScsiResponse(int status, byte[] data, String error) {
            this.status = status;
            this.data = data;
            this.error = error;
        }
    }

    private int nextTag = 1;

    public static UsbDevice findTargetMassStorageDevice(UsbManager usbManager) {
        if (usbManager == null) return null;
        UsbDevice fallback = null;
        for (UsbDevice dev : usbManager.getDeviceList().values()) {
            boolean hasMassStorage = hasMassStorageBotInterface(dev);
            if (!hasMassStorage) continue;
            if (dev.getVendorId() == REALTEK_VID && dev.getProductId() == RTL9210_PID) {
                return dev;
            }
            if (fallback == null) {
                fallback = dev;
            }
        }
        return fallback;
    }

    public static boolean hasMassStorageBotInterface(UsbDevice device) {
        return findBotInterface(device) != null;
    }

    public static UsbInterface findBotInterface(UsbDevice device) {
        if (device == null) return null;
        UsbInterface fallback = null;
        for (int i = 0; i < device.getInterfaceCount(); i++) {
            UsbInterface iface = device.getInterface(i);
            if (iface.getInterfaceClass() == UsbConstants.USB_CLASS_MASS_STORAGE) {
                // Prefer SCSI transparent (0x06) + Bulk-Only Transport (0x50)
                if (iface.getInterfaceSubclass() == 0x06 && iface.getInterfaceProtocol() == 0x50) {
                    return iface;
                }
                if (iface.getInterfaceProtocol() == 0x50 && fallback == null) {
                    fallback = iface;
                }
            }
        }
        return fallback;
    }

    public Result executeSafeStop(UsbManager usbManager, UsbDevice device, int mode, Logger logger) {
        if (device == null) {
            return new Result(false, "USB-накопичувач не знайдено.", null);
        }

        UsbInterface botIface = findBotInterface(device);
        if (botIface == null) {
            logger.log("ERROR: Не знайдено BOT інтерфейс (class 0x08, proto 0x50).");
            return new Result(false, "Не знайдено інтерфейс USB Mass Storage (BOT).", null);
        }

        UsbEndpoint epOut = null;
        UsbEndpoint epIn = null;
        for (int i = 0; i < botIface.getEndpointCount(); i++) {
            UsbEndpoint ep = botIface.getEndpoint(i);
            if (ep.getType() == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                if (ep.getDirection() == UsbConstants.USB_DIR_OUT) {
                    epOut = ep;
                } else if (ep.getDirection() == UsbConstants.USB_DIR_IN) {
                    epIn = ep;
                }
            }
        }

        if (epOut == null || epIn == null) {
            logger.log("ERROR: Відсутні Bulk IN/OUT endpoints.");
            return new Result(false, "Не знайдено Bulk endpoints.", null);
        }

        logger.log(String.format(Locale.US,
                "Відкриваю %04X:%04X (%s), iface=%d alt=%d proto=0x%02X",
                device.getVendorId(), device.getProductId(),
                safeStr(device.getProductName()),
                botIface.getId(), botIface.getAlternateSetting(), botIface.getInterfaceProtocol()));

        UsbDeviceConnection conn = usbManager.openDevice(device);
        if (conn == null) {
            logger.log("ERROR: openDevice() повернув null (немає USB-дозволу?).");
            return new Result(false, "Не вдалося відкрити USB-пристрій (перевірте дозвіл).", null);
        }

        boolean claimed = false;
        boolean keepHeld = false;
        try {
            // force=true detaches kernel uas / usb-storage driver
            claimed = conn.claimInterface(botIface, true);
            logger.log("claimInterface(force=true): " + claimed);
            if (!claimed) {
                return new Result(false, "Не вдалося захопити USB-інтерфейс (можливо, диск зайнятий системою).", null);
            }

            // Switch RTL9210C from UAS (alt 1) to BOT (alt 0)
            boolean setIf = conn.setInterface(botIface);
            logger.log("setInterface(BOT alt=" + botIface.getAlternateSetting() + "): " + setIf);
            sleepQuietly(120);

            // Step 1: INQUIRY to confirm BOT communication
            byte[] inquiryCdb = new byte[]{0x12, 0x00, 0x00, 0x00, 0x24, 0x00};
            ScsiResponse inq = sendScsi(conn, epOut, epIn, inquiryCdb, 36, true, TIMEOUT_MS, logger);
            if (inq.status != 0) {
                logger.log("INQUIRY перша спроба не пройшла (" + inq.error + "), виконую BOT Reset...");
                botResetAndClearHalt(conn, botIface, epOut, epIn, logger);
                sleepQuietly(200);
                inq = sendScsi(conn, epOut, epIn, inquiryCdb, 36, true, TIMEOUT_MS, logger);
            }

            if (inq.status == 0 && inq.data != null && inq.data.length >= 36) {
                String vendor = new String(inq.data, 8, 8, StandardCharsets.US_ASCII).trim();
                String product = new String(inq.data, 16, 16, StandardCharsets.US_ASCII).trim();
                String rev = new String(inq.data, 32, 4, StandardCharsets.US_ASCII).trim();
                logger.log("INQUIRY OK: " + vendor + " / " + product + " / rev " + rev);
            } else {
                logger.log("WARN: INQUIRY status=" + inq.status + " (" + inq.error + ")");
            }

            // Step 2: TEST UNIT READY (+ REQUEST SENSE if Unit Attention)
            byte[] turCdb = new byte[]{0x00, 0x00, 0x00, 0x00, 0x00, 0x00};
            ScsiResponse tur = sendScsi(conn, epOut, epIn, turCdb, 0, false, TIMEOUT_MS, logger);
            if (tur.status == 1) {
                logRequestSense(conn, epOut, epIn, "TUR", logger);
                tur = sendScsi(conn, epOut, epIn, turCdb, 0, false, TIMEOUT_MS, logger);
            }
            logger.log("TEST UNIT READY: status=" + tur.status);

            // Step 3: SYNCHRONIZE CACHE (10) -> NVMe Flush
            byte[] syncCdb = new byte[]{0x35, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00};
            ScsiResponse sync = sendScsi(conn, epOut, epIn, syncCdb, 0, false, STOP_TIMEOUT_MS, logger);
            if (sync.status == 1) {
                logRequestSense(conn, epOut, epIn, "SYNC_CACHE", logger);
            }
            logger.log("SYNCHRONIZE CACHE (10): status=" + sync.status
                    + (sync.error != null ? " (" + sync.error + ")" : " (OK)"));

            // Step 4: START STOP UNIT (0x1B) -> Clean NVMe Shutdown / Power Off
            byte ssuFlags;
            String modeLabel;
            if (mode == MODE_LINUX_STOP) {
                ssuFlags = 0x00; // START=0, LOEJ=0
                modeLabel = "Linux STOP (0x00)";
            } else if (mode == MODE_STANDBY) {
                ssuFlags = 0x30; // POWER CONDITION=3 (STANDBY)
                modeLabel = "STANDBY (0x30)";
            } else {
                ssuFlags = 0x02; // START=0, LOEJ=1
                modeLabel = "macOS EJECT (0x02)";
            }

            byte[] ssuCdb = new byte[]{0x1B, 0x00, 0x00, 0x00, ssuFlags, 0x00};
            logger.log("Надсилаю START STOP UNIT [" + modeLabel + "]...");
            ScsiResponse ssu = sendScsi(conn, epOut, epIn, ssuCdb, 0, false, STOP_TIMEOUT_MS, logger);

            if (ssu.status == 0) {
                logger.log("START STOP UNIT OK (CSW=0x00)! Утримую USB-блокування, щоб Android не розбудив SSD.");
                keepHeld = true;
                HeldLock lock = new HeldLock(conn, botIface, device.getDeviceName());
                return new Result(true, "SSD зупинено (" + modeLabel + ") і заблоковано. Витягайте кабель!", lock);
            } else if (ssu.status == 1) {
                logRequestSense(conn, epOut, epIn, "START_STOP", logger);
                return new Result(false, "Контролер повернув CHECK CONDITION на START STOP UNIT (див. лог).", null);
            } else {
                logger.log("WARN: START STOP UNIT повернув status=" + ssu.status + " (" + ssu.error + ")");
                return new Result(false, "Помилка передачі START STOP UNIT: " + ssu.error, null);
            }
        } finally {
            if (!keepHeld) {
                if (claimed) {
                    try {
                        conn.releaseInterface(botIface);
                    } catch (Exception ignored) {
                    }
                }
                try {
                    conn.close();
                } catch (Exception ignored) {
                }
            }
        }
    }

    private void logRequestSense(UsbDeviceConnection conn, UsbEndpoint epOut, UsbEndpoint epIn,
                                 String label, Logger logger) {
        byte[] senseCdb = new byte[]{0x03, 0x00, 0x00, 0x00, 0x12, 0x00};
        ScsiResponse sense = sendScsi(conn, epOut, epIn, senseCdb, 18, true, TIMEOUT_MS, logger);
        if (sense.status == 0 && sense.data != null && sense.data.length >= 14) {
            int senseKey = sense.data[2] & 0x0F;
            int asc = sense.data[12] & 0xFF;
            int ascq = sense.data[13] & 0xFF;
            logger.log(String.format(Locale.US,
                    "REQUEST SENSE (%s): Key=0x%02X ASC=0x%02X ASCQ=0x%02X",
                    label, senseKey, asc, ascq));
        } else {
            logger.log("REQUEST SENSE (" + label + ") failed: " + sense.error);
        }
    }

    private ScsiResponse sendScsi(UsbDeviceConnection conn, UsbEndpoint epOut, UsbEndpoint epIn,
                                  byte[] cdb, int dataLen, boolean dirIn, int timeoutMs, Logger logger) {
        int tag = nextTag++;
        ByteBuffer cbwBuf = ByteBuffer.allocate(31).order(ByteOrder.LITTLE_ENDIAN);
        cbwBuf.putInt(CBW_SIGNATURE);
        cbwBuf.putInt(tag);
        cbwBuf.putInt(dataLen);
        cbwBuf.put((byte) (dirIn ? 0x80 : 0x00));
        cbwBuf.put((byte) 0x00); // LUN 0
        cbwBuf.put((byte) cdb.length);
        cbwBuf.put(cdb);
        byte[] cbw = cbwBuf.array();

        int sent = conn.bulkTransfer(epOut, cbw, cbw.length, timeoutMs);
        if (sent != cbw.length) {
            return new ScsiResponse(-1, null, "CBW bulkTransfer OUT failed: " + sent);
        }

        byte[] data = null;
        if (dataLen > 0) {
            data = new byte[dataLen];
            UsbEndpoint dataEp = dirIn ? epIn : epOut;
            int xfer = conn.bulkTransfer(dataEp, data, dataLen, timeoutMs);
            if (xfer < 0) {
                // Per BOT spec, clear stall on data endpoint and still read CSW
                clearHalt(conn, dataEp);
            }
        }

        byte[] csw = new byte[13];
        int rcv = conn.bulkTransfer(epIn, csw, csw.length, timeoutMs);
        if (rcv < 0) {
            clearHalt(conn, epIn);
            rcv = conn.bulkTransfer(epIn, csw, csw.length, timeoutMs);
        }
        if (rcv != 13) {
            return new ScsiResponse(-1, data, "CSW bulkTransfer IN failed: " + rcv);
        }

        ByteBuffer cswBuf = ByteBuffer.wrap(csw).order(ByteOrder.LITTLE_ENDIAN);
        int sig = cswBuf.getInt();
        int respTag = cswBuf.getInt();
        int residue = cswBuf.getInt();
        int status = cswBuf.get() & 0xFF;

        if (sig != CSW_SIGNATURE || respTag != tag) {
            return new ScsiResponse(-1, data,
                    String.format(Locale.US, "Invalid CSW sig=0x%08X tag=%d (expected %d)", sig, respTag, tag));
        }

        return new ScsiResponse(status, data, status == 0 ? null : "CSW status=" + status + " residue=" + residue);
    }

    private void botResetAndClearHalt(UsbDeviceConnection conn, UsbInterface iface,
                                      UsbEndpoint epOut, UsbEndpoint epIn, Logger logger) {
        int r = conn.controlTransfer(0x21, 0xFF, 0, iface.getId(), null, 0, 2000);
        logger.log("BOT Mass Storage Reset: " + r);
        clearHalt(conn, epIn);
        clearHalt(conn, epOut);
    }

    private void clearHalt(UsbDeviceConnection conn, UsbEndpoint ep) {
        conn.controlTransfer(0x02, 0x01, 0, ep.getAddress(), null, 0, 1000);
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }

    private static String safeStr(String s) {
        return s == null ? "USB Mass Storage" : s;
    }
}
