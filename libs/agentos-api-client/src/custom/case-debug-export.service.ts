import { HttpClient, HttpResponse } from '@angular/common/http'
import { inject, Injectable } from '@angular/core'
import { map, Observable } from 'rxjs'
import { Configuration } from '../lib/configuration'

/** A downloaded case debug export: the ZIP archive and the name the server gave it. */
export interface CaseDebugExportFile {
  blob: Blob
  fileName: string
}

/**
 * CaseDebugExportService — hand-written wrapper for `GET /api/cases/{id}/debug-export`.
 *
 * The endpoint returns a ZIP archive (`application/zip`). Like the YAML exports, it is called with HttpClient
 * directly: the generated client would negotiate JSON and could not read the file name from `Content-Disposition`.
 */
@Injectable({ providedIn: 'root' })
export class CaseDebugExportService {
  private readonly http = inject(HttpClient)
  private readonly config = inject(Configuration)

  /** Fetch the debug export of a case (with the sub-cases the user may read). */
  download(caseId: string): Observable<CaseDebugExportFile> {
    const url = `${this.config.basePath}/api/cases/${encodeURIComponent(caseId)}/debug-export`
    return this.http
      .get(url, { headers: { Accept: 'application/zip' }, responseType: 'blob', observe: 'response' })
      .pipe(
        map((response: HttpResponse<Blob>) => ({
          blob: response.body ?? new Blob([], { type: 'application/zip' }),
          fileName:
            fileNameOf(response.headers.get('Content-Disposition')) ?? `agentos-case-${caseId.slice(0, 8)}-debug.zip`,
        }))
      )
  }
}

/** The `filename` of a `Content-Disposition: attachment; filename="…"` header, or null. */
export function fileNameOf(contentDisposition: string | null): string | null {
  const match = contentDisposition?.match(/filename="?([^";]+)"?/i)
  return match?.[1]?.trim() || null
}
