import { Routes } from '@angular/router'

export const routes: Routes = [
  { path: '', pathMatch: 'full', redirectTo: 'watches' },
  {
    path: 'watches',
    loadComponent: () => import('./features/watches/watch-list.component').then((m) => m.WatchListComponent),
    title: 'Surveillances · coday-durable',
  },
  {
    path: 'watches/new',
    loadComponent: () => import('./features/watch-form/watch-form.component').then((m) => m.WatchFormComponent),
    title: 'Nouvelle surveillance · coday-durable',
  },
  {
    path: 'watches/:id/edit',
    loadComponent: () => import('./features/watch-form/watch-form.component').then((m) => m.WatchFormComponent),
    title: 'Modifier · coday-durable',
  },
  {
    path: 'watches/:id',
    loadComponent: () => import('./features/watch-detail/watch-detail.component').then((m) => m.WatchDetailComponent),
    title: 'Surveillance · coday-durable',
  },
  {
    path: 'incidents/:id',
    loadComponent: () => import('./features/incident/incident.component').then((m) => m.IncidentComponent),
    title: 'Incident · coday-durable',
  },
  { path: '**', redirectTo: 'watches' },
]
