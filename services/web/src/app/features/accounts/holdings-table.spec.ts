import { TestBed } from '@angular/core/testing';
import { provideZonelessChangeDetection } from '@angular/core';
import { provideRouter } from '@angular/router';
import { Holding } from '../../core/models';
import { HoldingsTableComponent } from './holdings-table';

describe('HoldingsTableComponent', () => {
  it("links a holding to its symbol's page, and leaves cash as words", () => {
    TestBed.configureTestingModule({
      providers: [provideZonelessChangeDetection(), provideRouter([])],
    });
    const holding: Holding = {
      id: 1,
      accountId: 7,
      symbol: 'AAPL',
      name: 'Apple',
      cash: false,
      securityType: 'stock',
      asOf: '2026-12-01',
      quantity: 10,
      lastPrice: 220,
      marketValue: 2200,
      costBasis: 1800,
      totalGainLoss: 400,
    } as Holding;
    const fixture = TestBed.createComponent(HoldingsTableComponent);
    fixture.componentRef.setInput('rows', [
      holding,
      { ...holding, id: 2, symbol: 'SPAXX', cash: true },
    ]);
    fixture.detectChanges();

    const root = fixture.nativeElement as HTMLElement;
    expect([...root.querySelectorAll('a')].map((a) => a.getAttribute('href'))).toEqual([
      '/markets/AAPL',
    ]);
    expect(root.textContent).toContain('SPAXX');
  });
});
