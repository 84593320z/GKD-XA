package android.content.pm;

import android.os.Binder;
import android.os.IBinder;
import android.os.IInterface;

public interface IPackageManager extends IInterface {
    abstract class Stub extends Binder implements IPackageManager {
        public static IPackageManager asInterface(IBinder binder) {
            throw new RuntimeException();
        }
    }

    IPackageInstaller getPackageInstaller();
    String[] getPackagesForUid(int uid);
    ApplicationInfo getApplicationInfo(String packageName, long flags, int userId);
}
