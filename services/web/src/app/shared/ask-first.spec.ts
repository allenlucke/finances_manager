import { Component, inject, provideZonelessChangeDetection } from '@angular/core';
import { TestBed } from '@angular/core/testing';
import { MatDialog } from '@angular/material/dialog';
import { Router, provideRouter } from '@angular/router';

import { AskFirst } from './ask-first';
import { answerAsked, asked } from './ask-first.testing';

@Component({ template: '<button type="button" (click)="press()">Remove</button>' })
class HostComponent {
  private readonly askFirst = inject(AskFirst);
  removed = 0;
  press(): void {
    this.askFirst.ask(
      {
        title: 'Remove the plan?',
        says: ['It is 10% of Paycheck.', 'The payments stay.'],
        verb: 'Remove the plan',
      },
      () => this.removed++,
    );
  }
}

describe('AskFirst', () => {
  let fixture: ReturnType<typeof TestBed.createComponent<HostComponent>>;
  const trigger = () => (fixture.nativeElement as HTMLElement).querySelector('button')!;
  const dialog = () => document.querySelector<HTMLElement>('[role="alertdialog"]');
  const settle = async () => {
    await fixture.whenStable();
    await new Promise((done) => setTimeout(done));
    await fixture.whenStable();
  };

  beforeEach(async () => {
    TestBed.configureTestingModule({
      providers: [
        provideZonelessChangeDetection(),
        provideRouter([{ path: '**', component: HostComponent }]),
      ],
    });
    fixture = TestBed.createComponent(HostComponent);
    document.body.append(fixture.nativeElement);
    await fixture.whenStable();
  });

  afterEach(() => TestBed.inject(MatDialog).closeAll());

  it('says what goes and what stays, and does nothing until told to', async () => {
    expect(asked()).toBeNull();
    trigger().click();
    expect(asked()).toBe(
      'Remove the plan? It is 10% of Paycheck. The payments stay. Keep it Remove the plan',
    );
    expect(fixture.componentInstance.removed).toBe(0);
    answerAsked('keep');
    expect(fixture.componentInstance.removed).toBe(0);
    expect(asked()).toBeNull();

    trigger().click();
    answerAsked('yes');
    expect(fixture.componentInstance.removed).toBe(1);
  });

  it('the keyboard starts on the button that changes nothing, and what it says is read out', async () => {
    trigger().click();
    await settle();
    await vi.waitFor(() => expect(document.activeElement?.textContent?.trim()).toBe('Keep it'));
    const says = document.getElementById(dialog()!.getAttribute('aria-describedby')!);
    expect(says?.textContent).toContain('The payments stay.');
    expect(dialog()!.getAttribute('aria-labelledby')).toBeTruthy();
  });

  it('Escape and leaving the screen are both a no', async () => {
    trigger().click();
    await settle();
    document.activeElement!.dispatchEvent(
      new KeyboardEvent('keydown', { key: 'Escape', keyCode: 27, bubbles: true }),
    );
    await vi.waitFor(() => expect(TestBed.inject(MatDialog).openDialogs).toHaveLength(0));

    trigger().click();
    await settle();
    await TestBed.inject(Router).navigateByUrl('/elsewhere');
    await vi.waitFor(() => expect(TestBed.inject(MatDialog).openDialogs).toHaveLength(0));
    expect(fixture.componentInstance.removed).toBe(0);
  });
});
