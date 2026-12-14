package app.glasshome.launcher;

/**
 * Lets TrailerWatch follow the YouTube player, and Control Centre show what's playing: Android
 * shares media sessions only with an app allowed to listen to notifications. It reads no
 * notifications. install.sh allows it (cmd notification allow_listener); without that, trailers
 * play in YouTube's bare player instead and Control Centre has no Now Playing row.
 */
public class MediaListener extends android.service.notification.NotificationListenerService {

    /**
     * Media sessions need the listener's approval, not its binding: it lets go as soon as Android
     * connects it (the approval stays), so the TV stops sending every notification into Home.
     * Android connects it again after a restart, and it lets go again.
     */
    @Override
    public void onListenerConnected() {
        requestUnbind();
    }
}
