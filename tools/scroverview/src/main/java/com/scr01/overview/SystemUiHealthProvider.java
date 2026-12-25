package com.scr01.overview;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;

import com.android.quickstep.RootTaskBridgeHealth;

import java.security.MessageDigest;

public class SystemUiHealthProvider extends ContentProvider {
    private static final String BUILD_ID = "scroverview-0.4.8";
    private static final String EXPECTED_CALLER = "com.scr01.scroot";
    private static final String EXPECTED_CALLER_CERT_SHA256 =
            "fbf17c01cd2051f94b72ee65b90f49bfd1920f10a6641c45cc3faeebe1371f7c";
    private static final String KEY_BROKER_READY = "broker_ready";
    private static final String KEY_BUILD_ID = "build_id";
    private static final String KEY_PROTOCOL = "protocol";
    private static final String KEY_QUICKSTEP_BOUND = "quickstep_bound";
    private static final String METHOD_STATUS = "status";
    private static final int PROTOCOL_VERSION = 1;
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        if (!callerIsTrusted()) {
            throw new SecurityException("Untrusted SCRoot health caller");
        }
        if (!METHOD_STATUS.equals(method) || arg != null || (extras != null && !extras.isEmpty())) {
            throw new IllegalArgumentException("Unsupported health request");
        }
        Bundle result = new Bundle();
        result.putInt(KEY_PROTOCOL, PROTOCOL_VERSION);
        result.putBoolean(KEY_QUICKSTEP_BOUND, TouchInteractionService.isSystemUiBound());
        result.putBoolean(KEY_BROKER_READY, RootTaskBridgeHealth.isReady());
        result.putString(KEY_BUILD_ID, BUILD_ID);
        return result;
    }

    private boolean callerIsTrusted() {
        Context context = getContext();
        if (context == null) {
            return false;
        }
        try {
            PackageManager pm = context.getPackageManager();
            String[] packages = pm.getPackagesForUid(Binder.getCallingUid());
            PackageInfo info = pm.getPackageInfo(EXPECTED_CALLER, PackageManager.GET_SIGNING_CERTIFICATES);
            SigningInfo signingInfo = info.signingInfo;
            if (signingInfo == null || signingInfo.hasMultipleSigners()) {
                return false;
            }
            Signature[] signers = signingInfo.getApkContentsSigners();
            if (signers == null || signers.length != 1) {
                return false;
            }
            String certHash = sha256(signers[0].toByteArray());
            return callerIdentityMatches(packages, certHash);
        } catch (Throwable ignored) {
            return false;
        }
    }

    static boolean callerIdentityMatches(String[] packages, String certSha256) {
        if (packages == null || packages.length != 1) {
            return false;
        }
        return EXPECTED_CALLER.equals(packages[0])
                && EXPECTED_CALLER_CERT_SHA256.equals(certSha256);
    }

    private static String sha256(byte[] data) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(data);
            char[] out = new char[digest.length * 2];
            for (int i = 0; i < digest.length; i++) {
                int v = digest[i] & 0xFF;
                out[i * 2] = HEX[v >>> 4];
                out[i * 2 + 1] = HEX[v & 0x0F];
            }
            return new String(out);
        } catch (Exception e) {
            return "";
        }
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        return null;
    }

    @Override
    public String getType(Uri uri) {
        return null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }
}
