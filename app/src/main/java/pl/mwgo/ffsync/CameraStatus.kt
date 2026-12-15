package pl.mwgo.ffsync

import android.content.Context
import androidx.annotation.ColorRes
import androidx.annotation.StringRes

/**
 * The camera's state in one word and one dot, the same on the gallery's empty
 * dashboard and on the shutter screen.
 */
enum class CameraStatus(@param:StringRes val label: Int, @param:ColorRes val color: Int) {
    UNCHOSEN(R.string.status_unchosen, R.color.status_offline),
    OFF(R.string.status_off, R.color.status_offline),
    WIFI(R.string.status_wifi, R.color.status_ready),
    BLUETOOTH(R.string.status_bluetooth, R.color.status_ready),
    CONNECTING(R.string.status_connecting, R.color.status_busy),
    FAILED(R.string.status_failed, R.color.status_error),
    SEARCHING(R.string.status_searching, R.color.status_busy),
    STANDBY(R.string.status_standby, R.color.status_offline);

    /** Bluetooth or Wi-Fi up: the camera answers. */
    val linked: Boolean get() = this == WIFI || this == BLUETOOTH

    companion object {
        /**
         * Wi-Fi in use wins over Bluetooth, and a ready Bluetooth link over the
         * last Wi-Fi failure, which the screens still spell out beside it.
         */
        fun of(
            chosen: Boolean,
            enabled: Boolean,
            wifi: Boolean,
            joining: Boolean,
            bluetooth: Boolean,
            failed: Boolean,
            cameraOn: Boolean,
            searching: Boolean = false,
        ): CameraStatus = when {
            !chosen -> UNCHOSEN
            !enabled -> OFF
            wifi -> WIFI
            joining -> CONNECTING
            bluetooth -> BLUETOOTH
            failed -> FAILED
            cameraOn -> CONNECTING
            searching -> SEARCHING
            else -> STANDBY
        }

        fun current(context: Context, prefs: Prefs = Prefs(context)): CameraStatus {
            val state = CameraPhotos.state
            return of(
                chosen = prefs.cameraAddress.isNotEmpty(),
                enabled = prefs.cameraEnabled,
                wifi = state is CameraPhotos.State.Ready || CameraPhotos.downloading,
                joining = state is CameraPhotos.State.Busy,
                bluetooth = CameraLinkService.instance?.ready == true,
                failed = state is CameraPhotos.State.Failed,
                cameraOn = FujifilmCamera.isOn(context),
                searching = CameraAutoConnect.searching ||
                    (CameraLinkService.running && CameraLinkService.instance?.ready != true),
            )
        }
    }
}
