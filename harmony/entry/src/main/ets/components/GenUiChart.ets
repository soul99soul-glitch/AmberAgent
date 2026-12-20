import { INK, INK2, LINE, META, LABEL } from '../design/tokens.ets';

export interface GenUiChartPoint {
  label: string;
  value: number;
}

const TURN: number = 2 * Math.PI;

@Component
export struct GenUiChart {
  @Prop @Watch('draw') points: GenUiChartPoint[] = [];
  @Prop @Watch('draw') kind: string = 'bar';
  @Prop @Watch('draw') ink: string = INK;
  @Prop unit: string = '';
  @Prop showValues: boolean = false;
  @State private selected: number = -1;
  private canvas: CanvasRenderingContext2D = new CanvasRenderingContext2D(new RenderingContextSettings(true));

  private total(): number {
    let total = 0;
    for (const point of this.points) total += Math.max(point.value, 0);
    return total;
  }

  private select(x: number, y: number): void {
    const n = this.points.length;
    const w = this.canvas.width;
    if (!n || !w) return;
    if (this.kind === 'donut' || this.kind === 'radar') {
      const angle = (Math.atan2(y - this.canvas.height / 2, x - w / 2) + Math.PI / 2 + TURN) % TURN;
      if (this.kind === 'radar') {
        this.selected = Math.round(angle / TURN * n) % n;
      } else {
        let target = angle / TURN * this.total();
        for (let i = 0; i < n; i++) {
          target -= Math.max(0, this.points[i].value);
          if (target < 0) { this.selected = i; break; }
        }
      }
    } else {
      this.selected = Math.min(n - 1, Math.max(0, Math.floor(x / w * n)));
    }
    this.draw();
  }

  private draw(): void {
    const c = this.canvas;
    const w = c.width;
    const h = c.height;
    if (w <= 0 || h <= 0) return;
    c.clearRect(0, 0, w, h);
    const n = this.points.length;
    if (!n) return;
    let min = 0;
    let max = 0;
    for (const p of this.points) {
      min = Math.min(min, p.value);
      max = Math.max(max, p.value);
    }
    const range = max - min || 1;
    const radius = Math.min(w, h) * 0.39;
    c.strokeStyle = this.ink;
    c.fillStyle = this.ink;
    c.globalAlpha = 1;
    c.lineWidth = 2;
    if (this.kind === 'donut') {
      const total = this.total();
      let angle = -Math.PI / 2;
      c.lineWidth = radius * 0.4;
      for (let i = 0; i < n && total > 0; i++) {
        const span = TURN * (Math.max(0, this.points[i].value) / total);
        c.beginPath();
        c.globalAlpha = i === this.selected ? 1 : 0.88 - (i % 4) * 0.17;
        c.arc(w / 2, h / 2, radius, angle, angle + span - Math.min(span * 0.04, 0.025));
        c.stroke();
        angle += span;
      }
      c.globalAlpha = 1;
      return;
    }
    if (this.kind === 'radar') {
      for (let ring = 1; ring <= 4; ring++) {
        c.beginPath();
        for (let i = 0; i < n; i++) {
          const angle = TURN * i / n;
          const r = radius * (ring === 4 ? (this.points[i].value - min) / range : ring / 3);
          const x = w / 2 + Math.sin(angle) * r;
          const y = h / 2 - Math.cos(angle) * r;
          if (i === 0) c.moveTo(x, y);
          else c.lineTo(x, y);
        }
        c.closePath();
        c.strokeStyle = ring === 4 ? this.ink : LINE;
        c.stroke();
      }
      c.globalAlpha = 0.18;
      c.fill();
      c.globalAlpha = 1;
      return;
    }
    const step = w / n;
    const base = 8 + max / range * (h - 16);
    c.beginPath();
    c.strokeStyle = LINE;
    c.moveTo(0, base);
    c.lineTo(w, base);
    c.stroke();
    c.strokeStyle = this.ink;
    c.beginPath();
    for (let i = 0; i < n; i++) {
      const x = step * (i + 0.5);
      const y = 8 + (max - this.points[i].value) / range * (h - 16);
      if (this.kind === 'bar') {
        const width = Math.min(30, step * 0.64);
        c.globalAlpha = this.selected === i ? 1 : 0.75;
        c.fillRect(x - width / 2, Math.min(y, base), width, Math.abs(base - y));
      } else if (i === 0) c.moveTo(x, y);
      else c.lineTo(x, y);
    }
    c.globalAlpha = 1;
    if (this.kind === 'bar') return;
    c.stroke();
    if (this.kind === 'area') {
      c.lineTo(w - step / 2, base);
      c.lineTo(step / 2, base);
      c.closePath();
      c.globalAlpha = 0.16;
      c.fill();
      c.globalAlpha = 1;
    }
    for (let i = 0; i < n; i++) {
      if (i !== this.selected && n > 1 && (this.kind === 'sparkline' || n > 32)) continue;
      c.beginPath();
      c.arc(step * (i + 0.5), 8 + (max - this.points[i].value) / range * (h - 16),
        i === this.selected ? 4 : 2.5, 0, TURN);
      c.fill();
    }
  }

  private reading(i: number): string {
    const point = this.points[i];
    return point ? `${point.label || String(i + 1)}  ${point.value}${this.unit}` : '';
  }

  build(): void {
    Column({ space: 5 }) {
      Canvas(this.canvas)
        .width('100%').height(this.kind === 'sparkline' ? 46 : 148)
        .onReady((): void => this.draw())
        .onSizeChange((): void => this.draw())
        .onTouch((event: TouchEvent): void => {
          if (event.type === TouchType.Down && event.touches.length) {
            this.select(event.touches[0].x, event.touches[0].y);
          }
        })
      if (this.showValues) {
        Flex({ wrap: FlexWrap.Wrap }) {
          ForEach(this.points, (point: GenUiChartPoint, i: number) => {
            Text(this.reading(i)).fontSize(LABEL).fontColor(i === this.selected ? this.ink : INK2)
              .margin({ right: 12, bottom: 4 })
              .onClick((): void => { this.selected = i; this.draw(); })
          })
        }
      } else if (this.selected >= 0 && this.selected < this.points.length) {
        Text(this.reading(this.selected)).fontSize(META).fontColor(this.ink)
      }
    }.width('100%')
  }
}
