package app.glasshome.launcher;

/**
 * Lets TrailerWatch follow the YouTube player, and Control Centre show what's playing: Android
 * shares media sessions only with an app allowed to listen to notifications. It reads no
 * notifications. install.sh allows it (cmd notification allow_listener); without that, trailers
 * play in YouTube's bare player instead and Control Centre has no Now Playing row.
 */
public class MediaListener extends android.service.notification.NotificationListenerService {
}
