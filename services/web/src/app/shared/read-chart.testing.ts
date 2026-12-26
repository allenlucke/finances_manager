/** Reads a drawn time chart back into days and dollars, by its own axis, for the specs. */
export function readLine(
  chart: Element | null,
  line = '.line',
): { across: number; dollars: number }[] {
  const points = chart?.querySelector(line)?.getAttribute('points');
  if (!chart || !points) return [];
  const rows = [...chart.querySelectorAll('svg > line')];
  const labels = [...chart.querySelectorAll('text.dollars')].map((t) => {
    const [, sign, figure, unit] = /^(-?)\$([\d,.]+)([KM]?)$/.exec(t.textContent!.trim())!;
    const size = Number(figure.replaceAll(',', '')) * ({ K: 1e3, M: 1e6 }[unit] ?? 1);
    return sign ? -size : size;
  });
  const at = (el: Element, name: string) => Number(el.getAttribute(name));
  const [low, high] = [rows[0], rows[rows.length - 1]];
  const [left, right] = [at(low, 'x1'), at(low, 'x2')];
  return points.split(' ').map((point) => {
    const [x, y] = point.split(',').map(Number);
    const up = (y - at(low, 'y1')) / (at(high, 'y1') - at(low, 'y1'));
    return {
      across: Math.round(((x - left) / (right - left)) * 100),
      dollars: Math.round(labels[0] + up * (labels[labels.length - 1] - labels[0])),
    };
  });
}
