import { HttpClient, HttpParams } from '@angular/common/http'
import { inject, Injectable } from '@angular/core'
import {
  Configuration,
  ExchangeDirectoryEntry,
  ExchangeDirectoryListing,
  ExchangeFileContent,
} from '@whoz-oss/agentos-api-client'
import { Observable } from 'rxjs'

/** URL segment of an exchange scope: the case files or the namespace shared files. */
export type ExchangeArchiveScope = 'cases' | 'namespaces'

/** The body of `POST .../files/extract`: the zip archive to extract, relative to the scope root. */
export interface ExchangeArchiveExtractRequest {
  path: string
}

/**
 * ExchangeArchiveApiService: the HTTP layer of zip archives in the file exchange: one method per endpoint, no state.
 * Components go through [ExchangeStateService]. Hand-written: the generated client does not know the `archive`
 * parameter nor the extract routes, and is not regenerated for them.
 *
 * `path` is relative to the archive root, `archive` is the path of the zip file in the scope.
 */
@Injectable({ providedIn: 'root' })
export class ExchangeArchiveApiService {
  private readonly http = inject(HttpClient)
  private readonly config = inject(Configuration)

  private base(scope: ExchangeArchiveScope, id: string): string {
    return `${this.config.basePath}/api/${scope}/${encodeURIComponent(id)}/files`
  }

  /** GET .../files/directory?archive=: one page of one folder of the archive. */
  browse(
    scope: ExchangeArchiveScope,
    id: string,
    archive: string,
    path: string,
    page: number,
    sort: 'NAME' | 'MODIFIED'
  ): Observable<ExchangeDirectoryListing> {
    const params = new HttpParams()
      .set('archive', archive)
      .set('path', path)
      .set('page', String(page))
      .set('sort', sort)
    return this.http.get<ExchangeDirectoryListing>(`${this.base(scope, id)}/directory`, { params })
  }

  /** GET .../files/content?archive=: the text of one entry of the archive. */
  content(scope: ExchangeArchiveScope, id: string, archive: string, path: string): Observable<ExchangeFileContent> {
    const params = new HttpParams().set('archive', archive).set('path', path)
    return this.http.get<ExchangeFileContent>(`${this.base(scope, id)}/content`, { params })
  }

  /** GET .../files/download?archive=: the raw bytes of one entry of the archive. */
  download(scope: ExchangeArchiveScope, id: string, archive: string, path: string): Observable<Blob> {
    const params = new HttpParams().set('archive', archive).set('path', path)
    return this.http.get(`${this.base(scope, id)}/download`, {
      params,
      responseType: 'blob',
      headers: { Accept: 'application/octet-stream' },
    })
  }

  /** POST .../files/extract: unpacks the zip archive [path] into a sibling folder and answers that folder. */
  extract(scope: ExchangeArchiveScope, id: string, path: string): Observable<ExchangeDirectoryEntry> {
    const body: ExchangeArchiveExtractRequest = { path }
    return this.http.post<ExchangeDirectoryEntry>(`${this.base(scope, id)}/extract`, body)
  }
}
