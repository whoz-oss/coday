import { ChangeDetectionStrategy, Component, input } from '@angular/core'
import { ConfigFile, ConfigFileStateEnum } from '@whoz-oss/agentos-api-client'
import { TagComponent } from '@whoz-oss/design-system'

/**
 * Where AgentOS reads a config of a namespace from, in short tags next to its scope:
 * - its file: `YAML` (or `SKILL.md`);
 * - a database copy that masks its file: `Database`, then `Out of sync` when the copy differs from the
 *   file, or `Masks YAML` when both say the same;
 * - the database alone: `Database`, only said when the namespace has config files.
 */
@Component({
  selector: 'agentos-config-file-tag',
  imports: [TagComponent],
  changeDetection: ChangeDetectionStrategy.OnPush,
  styles: `
    :host {
      display: contents;
    }
  `,
  template: `
    @if (file(); as entry) {
      @if (entry.state === fileState) {
        <ds-tag variant="neutral" [attr.title]="'AgentOS uses ' + entry.path">{{ fileLabel() }}</ds-tag>
      } @else {
        <ds-tag variant="neutral" [attr.title]="'AgentOS uses this database copy and ignores ' + entry.path">
          Database
        </ds-tag>
        @if (entry.modified) {
          <ds-tag
            variant="warning"
            [attr.title]="
              'This database copy differs from ' +
              entry.path +
              '. Edit it to see the differences, then write it to the file or discard it.'
            "
          >
            Out of sync
          </ds-tag>
        } @else {
          <ds-tag variant="outline" [attr.title]="entry.path + ' says the same as this database copy, which masks it'">
            Masks {{ fileLabel() }}
          </ds-tag>
        }
      }
    } @else if (showDatabase()) {
      <ds-tag variant="neutral" title="Stored in the database only: no file of this namespace defines it">
        Database
      </ds-tag>
    }
  `,
})
export class ConfigFileTagComponent {
  /** The entry of this config in the namespace's config files, if a file defines it. */
  readonly file = input<ConfigFile | undefined>()
  /** How the lists already name the file of this kind: `YAML`, or `SKILL.md` for a skill. */
  readonly fileLabel = input('YAML')
  readonly showDatabase = input(false)

  protected readonly fileState = ConfigFileStateEnum.FILE
}
