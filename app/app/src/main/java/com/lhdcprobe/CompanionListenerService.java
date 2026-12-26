package com.lhdcprobe;

import android.companion.AssociationInfo;
import android.companion.CompanionDeviceService;
import android.util.Log;

/**
 * CDM 设备在场回调：耳机 ACL 连接时由系统（companiondevice 服务）主动绑定并拉起
 * 本进程——这是"无无障碍、无常驻通知"的唤醒路径。到达时间在 ACL 层，可能早于
 * A2DP 建流，真正的修复由 DirectorCore.scheduleAutoFix 内部等待 A2DP 就绪。
 */
@androidx.annotation.RequiresApi(31)
public class CompanionListenerService extends CompanionDeviceService {

    private static final String TAG = "LHDCDirector";

    @Override
    @androidx.annotation.RequiresApi(36)
    public void onDevicePresenceEvent(android.companion.DevicePresenceEvent event) {
        if (event.getEvent() != android.companion.DevicePresenceEvent.EVENT_BT_CONNECTED) return;
        android.companion.CompanionDeviceManager cdm = getSystemService(android.companion.CompanionDeviceManager.class);
        if (cdm == null) return;
        try {
            for (AssociationInfo info : cdm.getMyAssociations()) {
                if (info.getId() == event.getAssociationId()) {
                    onDeviceAppeared(info);
                    return;
                }
            }
        } catch (SecurityException e) {
            Log.w(TAG, "CDM unavailable", e);
        }
    }

    @Override
    @androidx.annotation.RequiresApi(33)
    public void onDeviceAppeared(AssociationInfo association) {
        String mac = null;
        try {
            if (association.getDeviceMacAddress() != null) mac = association.getDeviceMacAddress().toString();
        } catch (Throwable ignored) {
        }
        Log.i(TAG, "CDM onDeviceAppeared id=" + association.getId());
        DirectorCore core = DirectorCore.get(this);
        core.log("CDM onDeviceAppeared mac=" + mac);
        if (mac != null) {
            core.scheduleAutoFix(mac, null);
        }
    }

    @Override
    @androidx.annotation.RequiresApi(33)
    public void onDeviceDisappeared(AssociationInfo association) {
        Log.i(TAG, "CDM onDeviceDisappeared id=" + association.getId());
        DirectorCore.get(this).log("CDM onDeviceDisappeared id=" + association.getId());
    }
}
