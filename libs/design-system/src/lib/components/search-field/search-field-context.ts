import { InjectionToken } from '@angular/core'

/**
 * Present when a dsControl sits inside a ds-search-field: the control then reserves room for the icon and the clear
 * slot.
 */
export const DS_SEARCH_FIELD = new InjectionToken<true>('DS_SEARCH_FIELD')
