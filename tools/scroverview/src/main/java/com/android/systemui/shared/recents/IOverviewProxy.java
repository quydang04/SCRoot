package com.android.systemui.shared.recents;

import android.graphics.Rect;
import android.graphics.Region;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.IInterface;
import android.os.Parcel;
import android.os.Parcelable;
import android.os.RemoteException;

/**
 * Exact IOverviewProxy AIDL contract matching Samsung SCR01 Android 11 SystemUI.
 * Transaction codes verified directly against SystemUI / SCROverview 0.4.7.
 */
public interface IOverviewProxy extends IInterface {
    String DESCRIPTOR = "com.android.systemui.shared.recents.IOverviewProxy";

    void onOverviewToggle() throws RemoteException;

    void onOverviewShown(boolean triggeredFromAltTab) throws RemoteException;

    void onOverviewHidden(boolean triggeredFromAltTab, boolean triggeredFromHomeKey)
            throws RemoteException;

    void onTip(int actionType, int viewType) throws RemoteException;

    void onActiveNavBarRegionChanges(Region activeRegion) throws RemoteException;

    void onInitialize(Bundle params) throws RemoteException;

    void onAssistantAvailable(boolean available) throws RemoteException;

    void onBackAction(boolean completed, int downX, int downY, boolean isButton, boolean gestureSwipeLeft)
            throws RemoteException;

    void onSystemUiStateChanged(int stateFlags) throws RemoteException;

    void onSplitScreenSecondaryBoundsChanged(Rect bounds, Rect stableInsets) throws RemoteException;

    void notifyPayInfo(boolean isShowing, int width) throws RemoteException;

    void onQuickScrubStart() throws RemoteException;

    void onQuickScrubEnd() throws RemoteException;

    abstract class Stub extends Binder implements IOverviewProxy {
        static final int TRANSACTION_onOverviewToggle = 7;
        static final int TRANSACTION_onOverviewShown = 8;
        static final int TRANSACTION_onOverviewHidden = 9;
        static final int TRANSACTION_onTip = 11;
        static final int TRANSACTION_onActiveNavBarRegionChanges = 12;
        static final int TRANSACTION_onInitialize = 13;
        static final int TRANSACTION_onAssistantAvailable = 14;
        static final int TRANSACTION_onBackAction = 16;
        static final int TRANSACTION_onSystemUiStateChanged = 17;
        static final int TRANSACTION_onSplitScreenSecondaryBoundsChanged = 18;
        static final int TRANSACTION_notifyPayInfo = 19;
        static final int TRANSACTION_onQuickScrubStart = 20;
        static final int TRANSACTION_onQuickScrubEnd = 21;

        public Stub() {
            attachInterface(this, DESCRIPTOR);
        }

        @Override
        public IBinder asBinder() {
            return this;
        }

        private static <T> T readTypedObject(Parcel parcel, Parcelable.Creator<T> creator) {
            if (parcel.readInt() != 0) {
                return creator.createFromParcel(parcel);
            }
            return null;
        }

        @Override
        public boolean onTransact(int code, Parcel data, Parcel reply, int flags)
                throws RemoteException {
            if (code >= FIRST_CALL_TRANSACTION && code <= LAST_CALL_TRANSACTION) {
                data.enforceInterface(DESCRIPTOR);
            }
            if (code == INTERFACE_TRANSACTION) {
                reply.writeString(DESCRIPTOR);
                return true;
            }
            switch (code) {
                case TRANSACTION_onOverviewToggle:
                    onOverviewToggle();
                    return true;
                case TRANSACTION_onOverviewShown:
                    onOverviewShown(data.readInt() != 0);
                    return true;
                case TRANSACTION_onOverviewHidden: {
                    boolean fromAltTab = data.readInt() != 0;
                    boolean fromHomeKey = data.readInt() != 0;
                    onOverviewHidden(fromAltTab, fromHomeKey);
                    return true;
                }
                case TRANSACTION_onTip: {
                    int actionType = data.readInt();
                    int viewType = data.readInt();
                    onTip(actionType, viewType);
                    return true;
                }
                case TRANSACTION_onActiveNavBarRegionChanges: {
                    Region region = readTypedObject(data, Region.CREATOR);
                    onActiveNavBarRegionChanges(region);
                    return true;
                }
                case TRANSACTION_onInitialize: {
                    Bundle params = readTypedObject(data, Bundle.CREATOR);
                    onInitialize(params);
                    return true;
                }
                case TRANSACTION_onAssistantAvailable:
                    onAssistantAvailable(data.readInt() != 0);
                    return true;
                case TRANSACTION_onBackAction: {
                    boolean completed = data.readInt() != 0;
                    int downX = data.readInt();
                    int downY = data.readInt();
                    boolean isButton = data.readInt() != 0;
                    boolean gestureSwipeLeft = data.readInt() != 0;
                    onBackAction(completed, downX, downY, isButton, gestureSwipeLeft);
                    return true;
                }
                case TRANSACTION_onSystemUiStateChanged:
                    onSystemUiStateChanged(data.readInt());
                    return true;
                case TRANSACTION_onSplitScreenSecondaryBoundsChanged: {
                    Rect bounds = readTypedObject(data, Rect.CREATOR);
                    Rect insets = readTypedObject(data, Rect.CREATOR);
                    onSplitScreenSecondaryBoundsChanged(bounds, insets);
                    return true;
                }
                case TRANSACTION_notifyPayInfo: {
                    boolean showing = data.readInt() != 0;
                    int width = data.readInt();
                    notifyPayInfo(showing, width);
                    return true;
                }
                case TRANSACTION_onQuickScrubStart:
                    onQuickScrubStart();
                    return true;
                case TRANSACTION_onQuickScrubEnd:
                    onQuickScrubEnd();
                    return true;
                default:
                    return super.onTransact(code, data, reply, flags);
            }
        }
    }
}
