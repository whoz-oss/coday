import { HttpErrorResponse } from '@angular/common/http'
import type { ProjectDeletionPreview } from '@whoz-oss/agentos-api-client'

/**
 * Whether what the user typed confirms the deletion: the name of the project, exact once trimmed. Case counts: two projects
 * can differ by it in nothing but their name, and a confirmation that matches loosely is not one.
 */
export function confirmsProjectName(typed: string, projectName: string): boolean {
  return projectName.trim() !== '' && typed.trim() === projectName.trim()
}

function plural(count: number, one: string, many: string): string {
  return `${count} ${count === 1 ? one : many}`
}

/** One line of what deleting a project removes: what it is, and what happens to it. */
export interface DeletionConsequence {
  /** What goes: "3 cases". */
  what: string
  /** What it means for the people concerned. */
  detail: string
}

/**
 * What deleting a project removes, as a list of lines the dialog shows under a clear warning: the cases (gone for every
 * member), the members and guests (they lose their place), the files (deleted for good). Nothing is listed that is not
 * there: a project with no guest says nothing of guests. Phrased as a list so that no sentence has to agree with a count.
 */
export function deletionConsequences(preview: ProjectDeletionPreview): DeletionConsequence[] {
  const lines: DeletionConsequence[] = [
    {
      what: plural(preview.caseCount, 'case', 'cases'),
      detail:
        'sub-cases included. They disappear from every list, for every member, and cannot be restored from Coday.',
    },
  ]
  if (preview.memberCount > 0) {
    lines.push({
      what: plural(preview.memberCount, 'member', 'members'),
      detail: 'lose their place in the project.',
    })
  }
  if (preview.guestCount > 0) {
    lines.push({
      what: plural(preview.guestCount, 'guest', 'guests'),
      detail: 'lose their only access: they have no role on the namespace.',
    })
  }
  if (preview.fileCount + preview.folderCount > 0) {
    const folders = preview.folderCount > 0 ? ` and ${plural(preview.folderCount, 'folder', 'folders')}` : ''
    lines.push({
      what: `${plural(preview.fileCount, 'file', 'files')}${folders}`,
      detail: 'of the project files, including its MEMORY.md, are permanently deleted.',
    })
  }
  return lines
}

/** What stays, said so that nobody wonders: the resources of the namespace the project only used. */
export const DELETION_UNAFFECTED = 'The agents and the integrations of the namespace are not affected.'

/** What the server answered to a preview or a delete, as a sentence for the dialog. */
export function deleteErrorMessage(err: unknown): string {
  if (err instanceof HttpErrorResponse) {
    switch (err.status) {
      case 403:
      case 404:
        return 'This project no longer exists, or you can no longer delete it.'
      case 409:
        return 'A case of this project is running. Stop it, then delete the project.'
    }
  }
  return 'The project could not be deleted. Please try again.'
}
