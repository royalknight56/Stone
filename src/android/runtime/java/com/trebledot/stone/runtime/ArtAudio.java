package com.trebledot.stone.runtime;

import android.media.AudioManager;
import android.os.IInterface;
import java.lang.reflect.Method;
import java.util.HashSet;
import java.util.Set;
import java.util.Map;
import java.util.HashMap;

/** Client-local audio player bookkeeping and focus. */
final class ArtAudio {
    private int nextPlayer=1;
    private final Set<Integer> players=new HashSet<>();
    private final Set<android.os.IBinder> loudnessDispatchers=new HashSet<>();
    private final Map<Integer,Set<Object>> loudnessSessions=new HashMap<>();
    private final Set<android.os.IBinder> spatializerDispatchers=new HashSet<>();

    synchronized Object call(Object instance,Method method,Object[] args) throws Exception {
        switch(method.getName()) {
            case "trackPlayer": { int id=nextPlayer++; players.add(id); return id; }
            case "releasePlayer": players.remove((Integer)args[0]); return null;
            case "playerAttributes": case "playerEvent": case "playerSessionId":
                if (!players.contains((Integer)args[0])) throw new IllegalArgumentException("Unknown local audio player");
                return null;
            // The host owns endpoint volume. Android tracks retain their own per-player gain.
            case "isVolumeFixed": return true;
            case "getStreamVolume": case "getStreamMaxVolume": case "getLastAudibleStreamVolume": return 0;
            case "getStreamMinVolume": return 0;
            case "isStreamMute": case "isMasterMute": case "isMicrophoneMuted": case "isBluetoothScoOn":
            case "isBluetoothA2dpOn": case "isSpeakerphoneOn": case "isAudioServerRunning":
                return false;
            case "getMode": return AudioManager.MODE_NORMAL;
            case "getRingerModeExternal": case "getRingerModeInternal": return AudioManager.RINGER_MODE_NORMAL;
            case "getDevicesForAttributes": return new java.util.ArrayList<>();
            case "registerPlaybackCallback": case "unregisterPlaybackCallback":
            case "registerRecordingCallback": case "unregisterRecordingCallback":
            case "registerAudioServerStateDispatcher": case "unregisterAudioServerStateDispatcher":
            case "registerModeDispatcher": case "unregisterModeDispatcher": return null;
            case "getActivePlaybackConfigurations": case "getActiveRecordingConfigurations": return new java.util.ArrayList<>();
            case "registerLoudnessCodecUpdatesDispatcher":
                loudnessDispatchers.add(((IInterface)args[0]).asBinder()); return null;
            case "unregisterLoudnessCodecUpdatesDispatcher":
                loudnessDispatchers.remove(((IInterface)args[0]).asBinder()); return null;
            case "startLoudnessCodecUpdates": {
                int session=(Integer)args[0];
                if(session<0) throw new IllegalArgumentException("Invalid audio session");
                loudnessSessions.computeIfAbsent(session,unused->new HashSet<>()); return null;
            }
            case "stopLoudnessCodecUpdates": loudnessSessions.remove((Integer)args[0]); return null;
            case "addLoudnessCodecInfo": {
                Set<Object> codecs=loudnessSessions.get((Integer)args[0]);
                if(codecs!=null) codecs.add(args[args.length-1]); return null;
            }
            case "removeLoudnessCodecInfo": {
                Set<Object> codecs=loudnessSessions.get((Integer)args[0]);
                if(codecs!=null) codecs.remove(args[args.length-1]); return null;
            }
            // No host speaker calibration is available. Use the codec's own defaults.
            case "getLoudnessParams": return new android.os.PersistableBundle();
            case "registerSpatializerCallback": spatializerDispatchers.add(((IInterface)args[0]).asBinder()); return null;
            case "unregisterSpatializerCallback": spatializerDispatchers.remove(((IInterface)args[0]).asBinder()); return null;
            case "getSpatializerImmersiveAudioLevel": return 0;
            case "isSpatializerEnabled": case "isSpatializerAvailable": case "isHeadTrackerAvailable":
            case "isSpatializerAvailableForDevice": case "canBeSpatialized": return false;
            case "getSpatializerCompatibleAudioDevices": return new java.util.ArrayList<>();
            case "getSupportedHeadTrackingModes": return new int[0];
            case "getActualHeadTrackingMode": case "getDesiredHeadTrackingMode": return -2;
            case "requestAudioFocus": return AudioManager.AUDIOFOCUS_REQUEST_FAILED;
            case "abandonAudioFocus": return AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
            default: throw new UnsupportedOperationException("ART audio service: "+method.getName());
        }
    }
}
