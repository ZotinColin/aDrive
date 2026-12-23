package io.github.wlyzqm.adrive.control;

import android.os.ParcelFileDescriptor;

interface IControlService {
    ParcelFileDescriptor execute(String operation, in String[] parameters) = 1;
    String diagnostic(in String[] parameters) = 2;
    // Shizuku's reserved transaction for teardown of a UserService.
    void destroy() = 16777114;
}
