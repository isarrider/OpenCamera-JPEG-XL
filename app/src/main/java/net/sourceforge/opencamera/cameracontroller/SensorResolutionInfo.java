package net.sourceforge.opencamera.cameracontroller;

import android.content.Context;
import android.graphics.ImageFormat;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.os.Build;
import android.util.Size;

import java.util.Arrays;
import java.util.Comparator;
import java.util.Set;

/** JXL fork: debug information about full ("maximum") sensor resolution support, shown in
 *  Settings -> About.
 *
 *  Background: many phones with 48/50/200 MP sensors (e.g. the Pixel 8 Pro main camera) bin 4
 *  pixels into 1 by default, so the normal Camera2 SCALER_STREAM_CONFIGURATION_MAP (which Open
 *  Camera uses for its photo resolutions) only offers ~12 MP. Since Android 12 a camera can
 *  advertise REQUEST_AVAILABLE_CAPABILITIES_ULTRA_HIGH_RESOLUTION_SENSOR and list the full sensor
 *  sizes in SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION, to be used with
 *  CaptureRequest.SENSOR_PIXEL_MODE = SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION.
 *  This class only reads and reports what the device advertises, for every camera ID including
 *  the physical cameras behind a logical multi-camera, so we can decide whether adding real
 *  full-resolution capture to the app is possible on a given phone. It does not change any
 *  camera behaviour.
 */
public class SensorResolutionInfo {
    /** Maximum number of sizes listed per format, largest first, to keep the About text readable. */
    private static final int MAX_SIZES = 3;

    private SensorResolutionInfo() {
    }

    /** Returns a multi-line report (starting with a newline) for all cameras, or a one-line note
     *  if the information isn't available. Never throws.
     */
    public static String getReport(Context context) {
        StringBuilder sb = new StringBuilder();
        sb.append("\n\n--- Full sensor resolution (JXL fork debug) ---");
        if( Build.VERSION.SDK_INT < Build.VERSION_CODES.S ) {
            sb.append("\nNot available: needs Android 12+");
            return sb.toString();
        }
        try {
            CameraManager manager = (CameraManager)context.getSystemService(Context.CAMERA_SERVICE);
            if( manager == null ) {
                sb.append("\nNo CameraManager");
                return sb.toString();
            }
            for(String id : manager.getCameraIdList()) {
                CameraCharacteristics characteristics = manager.getCameraCharacteristics(id);
                appendCamera(sb, id, characteristics, false);
                // Physical cameras behind a logical camera (e.g. main/ultrawide/tele behind camera 0)
                // can advertise full resolution even if the logical camera doesn't.
                Set<String> physical_ids = characteristics.getPhysicalCameraIds();
                for(String physical_id : physical_ids) {
                    try {
                        appendCamera(sb, physical_id, manager.getCameraCharacteristics(physical_id), true);
                    }
                    catch(Exception e) {
                        sb.append("\n  physical ").append(physical_id).append(": error ").append(e.getClass().getSimpleName());
                    }
                }
            }
        }
        catch(Exception e) {
            sb.append("\nError: ").append(e.getClass().getSimpleName()).append(": ").append(e.getMessage());
        }
        return sb.toString();
    }

    private static void appendCamera(StringBuilder sb, String id, CameraCharacteristics characteristics, boolean physical) {
        String indent = physical ? "\n    " : "\n  ";
        sb.append(physical ? "\n  physical " : "\nCamera ").append(id);
        Integer facing = characteristics.get(CameraCharacteristics.LENS_FACING);
        if( facing != null ) {
            sb.append(facing == CameraCharacteristics.LENS_FACING_BACK ? " [back]" : facing == CameraCharacteristics.LENS_FACING_FRONT ? " [front]" : " [external]");
        }
        float [] focal_lengths = characteristics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        if( focal_lengths != null && focal_lengths.length > 0 ) {
            sb.append(" f=").append(focal_lengths[0]).append("mm");
        }

        // Pixel array: the physical sensor size; for a binning sensor e.g. 8160x6144 (50 MP)
        Size pixel_array = characteristics.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE);
        if( pixel_array != null ) {
            sb.append(indent).append("Pixel array: ").append(formatSize(pixel_array));
        }
        Size pixel_array_max = characteristics.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE_MAXIMUM_RESOLUTION);
        if( pixel_array_max != null ) {
            sb.append(indent).append("Pixel array (max-res mode): ").append(formatSize(pixel_array_max));
        }

        // Capability flag that the full-resolution mode is offered to apps
        boolean uhr = false;
        int [] capabilities = characteristics.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
        if( capabilities != null ) {
            for(int capability : capabilities) {
                if( capability == CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_ULTRA_HIGH_RESOLUTION_SENSOR ) {
                    uhr = true;
                    break;
                }
            }
        }
        sb.append(indent).append("ULTRA_HIGH_RESOLUTION_SENSOR: ").append(uhr ? "YES" : "no");

        // Normal map (what Open Camera uses today), incl. the "high resolution" [no burst] sizes
        StreamConfigurationMap configs = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        if( configs != null ) {
            sb.append(indent).append("Default JPEG: ").append(formatSizes(configs.getOutputSizes(ImageFormat.JPEG)));
            Size [] hires = configs.getHighResolutionOutputSizes(ImageFormat.JPEG);
            if( hires != null && hires.length > 0 ) {
                sb.append(indent).append("Default JPEG [no burst]: ").append(formatSizes(hires));
            }
            // YUV_420_888 is what JXL photos are encoded from (no JPEG in between), so its largest
            // size decides the maximum resolution of those photos
            sb.append(indent).append("Default YUV: ").append(formatSizes(configs.getOutputSizes(ImageFormat.YUV_420_888)));
            Size [] hires_yuv = configs.getHighResolutionOutputSizes(ImageFormat.YUV_420_888);
            if( hires_yuv != null && hires_yuv.length > 0 ) {
                sb.append(indent).append("Default YUV [no burst]: ").append(formatSizes(hires_yuv));
            }
        }

        // Max-resolution map: only filled if the sensor offers SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION
        StreamConfigurationMap configs_max = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION);
        if( configs_max == null ) {
            sb.append(indent).append("Max-res map: none");
        }
        else {
            sb.append(indent).append("Max-res JPEG: ").append(formatSizes(configs_max.getOutputSizes(ImageFormat.JPEG)));
            sb.append(indent).append("Max-res YUV: ").append(formatSizes(configs_max.getOutputSizes(ImageFormat.YUV_420_888)));
            sb.append(indent).append("Max-res RAW: ").append(formatSizes(configs_max.getOutputSizes(ImageFormat.RAW_SENSOR)));
        }
    }

    /** Formats the largest MAX_SIZES sizes as "8160x6144 (50.1 MP), ..." or "none". */
    private static String formatSizes(Size [] sizes) {
        if( sizes == null || sizes.length == 0 ) {
            return "none";
        }
        Size [] sorted = sizes.clone();
        Arrays.sort(sorted, new Comparator<Size>() {
            @Override
            public int compare(Size a, Size b) {
                return Long.compare((long)b.getWidth() * b.getHeight(), (long)a.getWidth() * a.getHeight());
            }
        });
        StringBuilder sb = new StringBuilder();
        for(int i=0;i<Math.min(MAX_SIZES, sorted.length);i++) {
            if( i > 0 ) {
                sb.append(", ");
            }
            sb.append(formatSize(sorted[i]));
        }
        if( sorted.length > MAX_SIZES ) {
            sb.append(" (+").append(sorted.length - MAX_SIZES).append(" smaller)");
        }
        return sb.toString();
    }

    private static String formatSize(Size size) {
        double mp = size.getWidth() * (double)size.getHeight() / 1.0e6;
        return size.getWidth() + "x" + size.getHeight() + String.format(java.util.Locale.US, " (%.1f MP)", mp);
    }
}
