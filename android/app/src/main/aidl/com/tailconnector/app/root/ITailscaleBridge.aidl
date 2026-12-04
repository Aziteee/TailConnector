package com.tailconnector.app.root;

import android.os.ParcelFileDescriptor;
import com.tailconnector.app.root.ITransferCallback;

interface ITailscaleBridge {
    String detectSocketPath(String customPath);
    String getStatusJson(String socketPath);
    String getFileTargetsJson(String socketPath);
    void pushFile(
        String transferId,
        String socketPath,
        String targetStableId,
        String fileName,
        in ParcelFileDescriptor pfd,
        long totalBytes,
        ITransferCallback callback
    );
    void cancelTransfer(String transferId);

    // KernelSU Native Daemon control & module management
    String getDaemonModuleState();
    String daemonControlRequest(String method, String path, String bodyJson);
    String runDaemonCtl(String action);
    String installKsuModule(String zipPath);
    String uninstallKsuModule();
}
