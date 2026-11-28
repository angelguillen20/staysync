import { useEffect, useState } from 'react';
import { getEstadisticas } from '../../services/dashboardService';
import AlertMessage from '../../components/common/AlertMessage';
import LoadingSpinner from '../../components/common/LoadingSpinner';
import { fmtFecha, hoyHotel } from '../../utils/fechas';

const clp = (v) => `$${Math.round(Number(v) || 0).toLocaleString('es-CL')}`;

function Cifra({ valor, nombre, detalle, icon }) {
  return (
    <div className="col-6 col-lg-3">
      <div className="card shadow-sm h-100">
        <div className="card-body">
          <div className="cifra">{valor}</div>
          <div className="fw-medium mt-2"><i className={`bi ${icon} me-1`} aria-hidden="true" />{nombre}</div>
          {detalle && <small className="text-muted">{detalle}</small>}
        </div>
      </div>
    </div>
  );
}

/* Resumen del día o del mes con lo que pasó en el hotel. Lo calcula la Lambda de estadísticas
   a partir de los eventos (Kinesis → DynamoDB), así que llega unos segundos después de cada movimiento. */
export default function EstadisticasRecepcion() {
  const [periodo, setPeriodo] = useState('dia');
  const [dia, setDia] = useState(hoyHotel());
  const [mes, setMes] = useState(hoyHotel().slice(0, 7));
  const [datos, setDatos] = useState(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState('');

  const fecha = periodo === 'dia' ? dia : mes;

  useEffect(() => {
    setLoading(true);
    setError('');
    getEstadisticas(periodo, fecha)
      .then(setDatos)
      .catch(err => setError(err.response?.data?.message ?? 'No se pudieron cargar las estadísticas.'))
      .finally(() => setLoading(false));
  }, [periodo, fecha]);

  const titulo = periodo === 'dia'
    ? fmtFecha(dia, { weekday: 'long', day: 'numeric', month: 'long' })
    : fmtFecha(`${mes}-01`, { month: 'long', year: 'numeric' });
  const d = datos ?? {};

  return (
    <div className="fade-in-up p-3 p-md-4">
      <div className="d-flex flex-wrap justify-content-between align-items-end gap-3 mb-4">
        <div>
          <h2 className="mb-1">Estadísticas</h2>
          <p className="text-muted mb-0">Cómo le fue al hotel: {titulo}.</p>
        </div>
        <div className="d-flex gap-2 align-items-center">
          <div className="btn-group" role="group" aria-label="Periodo">
            {[['dia', 'Día'], ['mes', 'Mes']].map(([valor, texto]) => (
              <button key={valor} type="button" aria-pressed={periodo === valor}
                      className={`btn ${periodo === valor ? 'btn-ss-dark' : 'btn-outline-secondary'}`}
                      onClick={() => setPeriodo(valor)}>{texto}</button>
            ))}
          </div>
          <label htmlFor="est-fecha" className="visually-hidden">{periodo === 'dia' ? 'Día' : 'Mes'}</label>
          {periodo === 'dia'
            ? <input id="est-fecha" type="date" className="form-control w-auto" value={dia} max={hoyHotel()}
                     onChange={e => e.target.value && setDia(e.target.value)} />
            : <input id="est-fecha" type="month" className="form-control w-auto" value={mes} max={hoyHotel().slice(0, 7)}
                     onChange={e => e.target.value && setMes(e.target.value)} />}
        </div>
      </div>

      <AlertMessage message={error} onClose={() => setError('')} />
      {loading && <LoadingSpinner message="Cargando…" />}

      {!loading && !error && (
        <>
          <p className="small fw-semibold text-muted mb-2">Reservas</p>
          <div className="row g-3 mb-4">
            <Cifra icon="bi-calendar-plus"  valor={d.reservasCreadas}     nombre="Nuevas" />
            <Cifra icon="bi-calendar-check" valor={d.reservasConfirmadas} nombre="Confirmadas" />
            <Cifra icon="bi-calendar-x"     valor={d.reservasCanceladas}  nombre="Canceladas" />
          </div>

          <p className="small fw-semibold text-muted mb-2">Movimiento de huéspedes</p>
          <div className="row g-3 mb-4">
            <Cifra icon="bi-box-arrow-in-right" valor={d.checkins}  nombre="Check-ins" />
            <Cifra icon="bi-box-arrow-right"    valor={d.checkouts} nombre="Check-outs" />
          </div>

          <p className="small fw-semibold text-muted mb-2">Dinero</p>
          <div className="row g-3 mb-4">
            <Cifra icon="bi-cash-coin"      valor={clp(d.ingresos)} nombre="Cobrado" detalle={`${d.pagos ?? 0} pago(s)`} />
            <Cifra icon="bi-arrow-counterclockwise" valor={clp(d.montoReembolsado)} nombre="Reembolsado" detalle={`${d.reembolsos ?? 0} reembolso(s)`} />
            <Cifra icon="bi-wallet2"        valor={clp((Number(d.ingresos) || 0) - (Number(d.montoReembolsado) || 0))} nombre="Neto" />
          </div>

          <p className="small text-muted">
            Cuenta lo que pasó en ese periodo (según la hora de Chile). Los datos llegan unos segundos después de cada movimiento.
          </p>
        </>
      )}
    </div>
  );
}
