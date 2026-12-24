import { Component, input } from '@angular/core';
import { MatTableModule } from '@angular/material/table';
import { amountClass, money } from '../../core/money';
import { Holding } from '../../core/models';

/** What one account holds, as its newest positions file said. Snapshot values, never live ones. */
@Component({
  selector: 'app-holdings-table',
  imports: [MatTableModule],
  templateUrl: './holdings-table.html',
  styles: 'table { width: 100%; }',
})
export class HoldingsTableComponent {
  readonly rows = input.required<Holding[]>();
  protected readonly columns = ['symbol', 'quantity', 'price', 'value', 'gain'];
  protected readonly money = money;
  protected readonly amountClass = amountClass;
}
