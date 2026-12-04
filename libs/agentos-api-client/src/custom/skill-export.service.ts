import { HttpClient } from '@angular/common/http'
import { inject, Injectable } from '@angular/core'
import { Observable } from 'rxjs'
import { Configuration } from '../lib/configuration'

/**
 * SkillExportService — hand-written wrapper for the YAML export endpoint.
 *
 * `GET /api/skills/{id}/export` returns `application/yaml` exclusively. The generated
 * `SkillControllerService.exportSkill()` offers both JSON and YAML in its Accept header and would
 * prefer JSON, so this service calls HttpClient directly with `Accept: application/yaml` and
 * `responseType: 'text'`, the same approach as `PromptExportService`.
 */
@Injectable({ providedIn: 'root' })
export class SkillExportService {
  private readonly http = inject(HttpClient)
  private readonly config = inject(Configuration)

  /**
   * Fetch a single skill as a YAML string, ready to be saved as a `.yaml` file.
   */
  exportAsYaml(id: string): Observable<string> {
    const url = `${this.config.basePath}/api/skills/${encodeURIComponent(id)}/export`
    return this.http.get(url, {
      headers: { Accept: 'application/yaml' },
      responseType: 'text',
    })
  }
}
