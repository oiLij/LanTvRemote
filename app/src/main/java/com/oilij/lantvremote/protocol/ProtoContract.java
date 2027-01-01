package com.oilij.lantvremote.protocol;

import com.oilij.lantvremote.proto.PairingMessage;
import com.oilij.lantvremote.proto.PairingRequest;
import com.oilij.lantvremote.proto.RemoteAppLinkLaunchRequest;
import com.oilij.lantvremote.proto.RemoteDirection;
import com.oilij.lantvremote.proto.RemoteEditInfo;
import com.oilij.lantvremote.proto.RemoteImeBatchEdit;
import com.oilij.lantvremote.proto.RemoteImeObject;
import com.oilij.lantvremote.proto.RemoteKeyCode;
import com.oilij.lantvremote.proto.RemoteKeyInject;
import com.oilij.lantvremote.proto.RemoteMessage;
import com.oilij.lantvremote.proto.RemoteTextFieldStatus;

/**
 * Protocol v2 contract constants and Protobuf message builders.
 * Explicitly references generated lite messages to verify Protobuf codegen.
 */
public final class ProtoContract {

    public static final int PAIRING_PORT = 6467;
    public static final int REMOTE_PORT = 6466;
    public static final int PROTOCOL_VERSION = 2;
    public static final String SERVICE_NAME = "androidtvremote2";

    private ProtoContract() {
    }

    public static PairingMessage buildPairingRequest(String clientName) {
        return PairingMessage.newBuilder()
                .setProtocolVersion(PROTOCOL_VERSION)
                .setStatus(PairingMessage.Status.STATUS_OK)
                .setPairingRequest(
                        PairingRequest.newBuilder()
                                .setServiceName(SERVICE_NAME)
                                .setClientName(clientName)
                                .build()
                )
                .build();
    }

    public static RemoteMessage buildShortKey(RemoteKeyCode keyCode) {
        return RemoteMessage.newBuilder()
                .setRemoteKeyInject(
                        RemoteKeyInject.newBuilder()
                                .setKeyCode(keyCode)
                                .setDirection(RemoteDirection.SHORT)
                                .build()
                )
                .build();
    }

    public static RemoteMessage buildAppLinkLaunch(String appLink) {
        return RemoteMessage.newBuilder()
                .setRemoteAppLinkLaunchRequest(
                        RemoteAppLinkLaunchRequest.newBuilder()
                                .setAppLink(appLink)
                                .build()
                )
                .build();
    }

    public static RemoteMessage buildImeBatchEdit(
            int imeCounter,
            int fieldCounter,
            int start,
            int end,
            String value
    ) {
        RemoteImeObject imeObject = RemoteImeObject.newBuilder()
                .setStart(start)
                .setEnd(end)
                .setValue(value)
                .build();

        RemoteEditInfo editInfo = RemoteEditInfo.newBuilder()
                .setInsert(1)
                .setTextFieldStatus(imeObject)
                .build();

        RemoteImeBatchEdit batchEdit = RemoteImeBatchEdit.newBuilder()
                .setImeCounter(imeCounter)
                .setFieldCounter(fieldCounter)
                .addEditInfo(editInfo)
                .build();

        return RemoteMessage.newBuilder()
                .setRemoteImeBatchEdit(batchEdit)
                .build();
    }

    public static String describeTextFieldStatus(RemoteTextFieldStatus status) {
        if (status == null) {
            return "";
        }
        return status.getLabel() + ": " + status.getValue();
    }
}
