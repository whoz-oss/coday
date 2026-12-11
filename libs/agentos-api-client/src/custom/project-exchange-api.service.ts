import { HttpClient, HttpParams } from '@angular/common/http'
import { Injectable, inject } from '@angular/core'
import { Observable } from 'rxjs'
import { Configuration } from '../lib/configuration'
import type { ExchangeDeleteResponse } from '../lib/model/exchange-delete-response'
import type { ExchangeDirectoryEntry } from '../lib/model/exchange-directory-entry'
import type { ExchangeDirectoryListing } from '../lib/model/exchange-directory-listing'
import type { ExchangeFileContent } from '../lib/model/exchange-file-content'
import type { ExchangeFileEntry } from '../lib/model/exchange-file-entry'
import type { ExchangeFileUpdateRequest } from '../lib/model/exchange-file-update-request'
import type { ExchangeFolderCreateRequest } from '../lib/model/exchange-folder-create-request'
import type { ExchangeFolderSummary } from '../lib/model/exchange-folder-summary'
import type { ExchangeManifest } from '../lib/model/exchange-manifest'
import type { ExchangeMoveRequest } from '../lib/model/exchange-move-request'

/**
 * ProjectExchangeApiService: hand-written client of the project file tree (/api/projects/{projectId}/files...),
 * the same shape as the namespace methods of the generated ExchangeControllerService with the project id in place of
 * the namespace id. Kept outside the generated files until the next OpenAPI regeneration (#2121).
 */
@Injectable({ providedIn: 'root' })
export class ProjectExchangeApiService {
  private readonly http = inject(HttpClient)
  private readonly config = inject(Configuration)

  private url(projectId: string, suffix: string): string {
    return `${this.config.basePath}/api/projects/${encodeURIComponent(projectId)}${suffix}`
  }

  private static pathParam(path: string): HttpParams {
    return new HttpParams().set('path', path)
  }

  browse(
    projectId: string,
    path?: string,
    page?: number,
    size?: number,
    sort?: 'NAME' | 'MODIFIED'
  ): Observable<ExchangeDirectoryListing> {
    let params = new HttpParams()
    if (path !== undefined && path !== null) params = params.set('path', path)
    if (page !== undefined && page !== null) params = params.set('page', page)
    if (size !== undefined && size !== null) params = params.set('size', size)
    if (sort !== undefined && sort !== null) params = params.set('sort', sort)
    return this.http.get<ExchangeDirectoryListing>(this.url(projectId, '/files/directory'), { params })
  }

  manifest(projectId: string): Observable<ExchangeManifest> {
    return this.http.get<ExchangeManifest>(this.url(projectId, '/files/manifest'))
  }

  content(projectId: string, path: string): Observable<ExchangeFileContent> {
    return this.http.get<ExchangeFileContent>(this.url(projectId, '/files/content'), {
      params: ProjectExchangeApiService.pathParam(path),
    })
  }

  /** Raw bytes of a file. */
  download(projectId: string, path: string): Observable<Blob> {
    return this.http.get(this.url(projectId, '/files/download'), {
      params: ProjectExchangeApiService.pathParam(path),
      responseType: 'blob',
    })
  }

  /** Uploads [file] into the folder [path] (the scope root when omitted). */
  upload(projectId: string, file: Blob, path?: string): Observable<ExchangeFileEntry> {
    const form = new FormData()
    form.append('file', file)
    const params = path ? ProjectExchangeApiService.pathParam(path) : new HttpParams()
    return this.http.post<ExchangeFileEntry>(this.url(projectId, '/files'), form, { params })
  }

  createFolder(projectId: string, body: ExchangeFolderCreateRequest): Observable<ExchangeDirectoryEntry> {
    return this.http.post<ExchangeDirectoryEntry>(this.url(projectId, '/folders'), body)
  }

  move(projectId: string, body: ExchangeMoveRequest): Observable<ExchangeDirectoryEntry> {
    return this.http.post<ExchangeDirectoryEntry>(this.url(projectId, '/files/move'), body)
  }

  folderSummary(projectId: string, path: string): Observable<ExchangeFolderSummary> {
    return this.http.get<ExchangeFolderSummary>(this.url(projectId, '/folders/summary'), {
      params: ProjectExchangeApiService.pathParam(path),
    })
  }

  deleteFolder(projectId: string, path: string): Observable<ExchangeDeleteResponse> {
    return this.http.delete<ExchangeDeleteResponse>(this.url(projectId, '/folders'), {
      params: ProjectExchangeApiService.pathParam(path),
    })
  }

  deleteFile(projectId: string, path: string): Observable<ExchangeDeleteResponse> {
    return this.http.delete<ExchangeDeleteResponse>(this.url(projectId, '/files'), {
      params: ProjectExchangeApiService.pathParam(path),
    })
  }

  updateContent(projectId: string, body: ExchangeFileUpdateRequest): Observable<ExchangeFileContent> {
    return this.http.put<ExchangeFileContent>(this.url(projectId, '/files/content'), body)
  }
}
