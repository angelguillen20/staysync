import apiClient from './apiClient';

export const getDashboard = () => apiClient.get('/dashboard').then(r => r.data);
export const getClima     = () => apiClient.get('/clima').then(r => r.data || null);
/* periodo: 'dia' (fecha YYYY-MM-DD) o 'mes' (fecha YYYY-MM) */
export const getEstadisticas = (periodo, fecha) =>
  apiClient.get('/dashboard/estadisticas', { params: { periodo, fecha } }).then(r => r.data);
