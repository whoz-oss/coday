import { Pipe, PipeTransform } from '@angular/core'
import { NotificationContent, NotificationPresentation, presentNotification } from '../utils/notification-content'

/**
 * The title and the detail of a notification, from the one wording shared by the bell, the Companion and the browser
 * pop-up.
 *
 * Usage in a template:
 *   @let p = n | agentosNotificationPresentation;
 *   {{ p.title }}
 */
@Pipe({
  name: 'agentosNotificationPresentation',
  pure: true,
})
export class NotificationPresentationPipe implements PipeTransform {
  transform(content: NotificationContent): NotificationPresentation {
    return presentNotification(content)
  }
}
