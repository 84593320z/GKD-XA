package li.gkd.aidl;

import android.content.Intent;
import android.content.IntentSender;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.os.ParcelFileDescriptor;
import li.gkd.aidl.IInstallResultListener;

interface IUserService {
    void destroy() = 16777114;
    Bitmap takeScreenshot(in Rect crop, int rotation) = 1;
    IntentSender createInstallResultSender(in Intent launchIntent, String callingPackage, int userId, IInstallResultListener listener) = 2;
    int createInstallSession(String packageName, long apkSize, String apkSha256, String installerPackage, String sessionInstallerPackage, @nullable String marketPackage, int userId) = 3;
    void writeInstallSession(int sessionId, in ParcelFileDescriptor apkFd) = 4;
    void commitInstallSession(int sessionId, in IntentSender statusReceiver) = 5;
    int inspectInstallSession(int sessionId, int userId) = 6;
    boolean abandonInstallSession(int sessionId, int userId) = 7;
    IntentSender createInstallSessionResultSender(int sessionId, in Intent launchIntent, String callingPackage, int userId, IInstallResultListener listener) = 8;
}
