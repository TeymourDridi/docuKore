import { HttpClient, HttpParams } from '@angular/common/http';
import { Injectable, inject } from '@angular/core';
import { Observable } from 'rxjs';
import {
  AgendaContext,
  AppointmentDayPage,
  AppointmentDetail,
  AppointmentHistoryPage,
  CreateAppointmentRequest,
  UpdateAppointmentRequest,
  UpdateAppointmentStatusRequest,
} from './appointment.model';

const endpoint = '/api/appointments';

@Injectable({ providedIn: 'root' })
export class AppointmentApi {
  private readonly http = inject(HttpClient);

  getContext(): Observable<AgendaContext> {
    return this.http.get<AgendaContext>(`${endpoint}/context`);
  }

  updateTimeZone(timeZone: string): Observable<AgendaContext> {
    return this.http.put<AgendaContext>(`${endpoint}/time-zone`, { timeZone });
  }

  listDay(date: string, page: number, size: number): Observable<AppointmentDayPage> {
    const params = new HttpParams().set('date', date).set('page', page).set('size', size);
    return this.http.get<AppointmentDayPage>(endpoint, { params });
  }

  get(id: string): Observable<AppointmentDetail> {
    return this.http.get<AppointmentDetail>(`${endpoint}/${encodeURIComponent(id)}`);
  }

  create(request: CreateAppointmentRequest): Observable<AppointmentDetail> {
    return this.http.post<AppointmentDetail>(endpoint, request);
  }

  update(id: string, request: UpdateAppointmentRequest): Observable<AppointmentDetail> {
    return this.http.patch<AppointmentDetail>(`${endpoint}/${encodeURIComponent(id)}`, request);
  }

  updateStatus(id: string, request: UpdateAppointmentStatusRequest): Observable<AppointmentDetail> {
    return this.http.patch<AppointmentDetail>(
      `${endpoint}/${encodeURIComponent(id)}/status`,
      request
    );
  }

  history(id: string, page = 0, size = 20): Observable<AppointmentHistoryPage> {
    const params = new HttpParams().set('page', page).set('size', size);
    return this.http.get<AppointmentHistoryPage>(`${endpoint}/${encodeURIComponent(id)}/history`, {
      params,
    });
  }
}
