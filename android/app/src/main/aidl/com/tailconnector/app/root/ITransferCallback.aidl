package com.tailconnector.app.root;

interface ITransferCallback {
    void onProgress(long bytesSent, long totalBytes);
    void onComplete(boolean success, String errorMessage);
}
